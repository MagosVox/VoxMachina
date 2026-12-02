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

// MIRROR: copied from audio/decode/FlacIntegerPcmSource.kt per charter.H1.
// Diff on DSP/transport changes.
// HERETICAL DELTA:
//   - package is heretical.decode
//   - implements heretical.source.SeekablePcmByteSource (not audio.source.SeekablePcmByteSource)
//   - uses heretical.decode.FlacNativeBridge.readFramesInteger + FlacNativeIntegerReadResult
//     (forked symbols; no new native work — the integer JNI symbols are already present)
//   - openDetachedReadFd uses content:// only (mirrors heretical.decode.FlacPcmSource pattern)
//   - No integer-eligibility gate (FLAC is always integer-native — the eligibility check lives
//     upstream in SinkSelector + the COMMIT-confirm, not in the decoder)
//   - No audio.* or engine.* imports (charter.H1)
//   - SELF-RELEASE-ON-GETOURCEINFO-FAILURE: when FlacNativeBridge.getSourceInfo() returns null
//     after a successful openFromFd(), open() closes the native handle via FlacNativeBridge.close()
//     before throwing. This prevents a handle leak when the caller abandons the object without
//     calling close() — the native resource is freed at the earliest safe point rather than
//     waiting for GC finalization. The sacred original (audio/decode/FlacIntegerPcmSource.kt)
//     does NOT implement this pattern. Mirror-sync note: when pulling updates from the sacred
//     original, do NOT revert this safety improvement (it is intentional heretical-path delta).
package com.voxmachinaaudio.player.heretical.decode

import android.content.Context
import android.net.Uri
import android.util.Log
import com.voxmachinaaudio.player.heretical.source.SeekablePcmByteSource
import java.util.concurrent.atomic.AtomicLong

/**
 * Integer bypass [SeekablePcmByteSource] backed by the native libFLAC decoder —
 * heretical integer passthrough pipeline.
 *
 * Mirrors [com.voxmachinaaudio.player.audio.decode.FlacIntegerPcmSource] with:
 * - Package is `heretical.decode`
 * - Implements [SeekablePcmByteSource] (heretical source contract)
 * - Uses [FlacNativeBridge.readFramesInteger] from `heretical.decode`
 *   (forked heretical JNI symbols — no new native work required)
 * - `openDetachedReadFd` accepts content:// only (mirrors [FlacPcmSource] — the
 *   heretical pipeline only sees SAF-granted URIs)
 * - No integer-eligibility gate — the decoder is always integer-native; eligibility
 *   is enforced upstream by [SinkSelector] + the COMMIT-time confirm
 *
 * libFLAC delivers right-justified int32 samples; the native WriteCallback packs them
 * to source bit depth little-endian bytes. No float conversion occurs anywhere in this
 * path — this is the untouched passthrough source.
 *
 * ## FD ownership
 *
 * Mirrors [FlacNativeBridge] KDoc contract exactly: native owns the FD after
 * [FlacNativeBridge.openFromFd] enters C++. Kotlin MUST NOT touch the FD after
 * `detachFd()`. [close] releases the decoder handle via [FlacNativeBridge.close].
 *
 * ## Usage contract
 *
 * [open] must be called before [readBytes]. [open] throws on failure. [close] must
 * be called exactly once, after the last [readBytes] call, from the pacing thread's
 * `finally` block (via [HereticalIntegerByteSource.close]).
 *
 * Zero [engine.*] / [audio.*] imports (charter.H1).
 */
internal class FlacIntegerPcmSource(
    private val context: Context,
    private val uri: Uri,
    private val sourceDescription: String = uri.lastPathSegment ?: uri.toString(),
) : SeekablePcmByteSource {

    internal companion object {
        private const val TAG = "H.FlacIntegerPcmSource"
    }

    private val nativeHandle = AtomicLong(0L)
    private var _sampleRateHz: Int = 0
    private var _channelCount: Int = 0
    private var _bitDepth: Int = 16
    private var _bytesPerSample: Int = 2
    private var _isExhausted: Boolean = false
    private var _totalSamples: Long = 0L
    private var framesDelivered: Long = 0L

    // Leftover buffer from native reads that exceeded the requested frame count
    private var pendingBuffer: ByteArray? = null
    private var pendingOffsetBytes: Int = 0
    private var pendingFrames: Int = 0

    override val sampleRateHz: Int get() = _sampleRateHz
    override val channelCount: Int get() = _channelCount
    override val bitDepth: Int get() = _bitDepth
    override val bytesPerSample: Int get() = _bytesPerSample
    override val isExhausted: Boolean get() = _isExhausted

    /** Total samples as reported by the FLAC stream INFO block. Settled at [open] time. */
    val totalSamples: Long get() = _totalSamples

    /**
     * Open the FLAC source in integer mode. Must be called before [readBytes]. Throws on failure.
     *
     * On failure the native handle is guaranteed to be released before the exception propagates —
     * no handle leak. Mirrors the [FlacPcmSource.open] self-release-on-info-failure pattern.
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
            throw IllegalStateException("FLAC open (integer) failed: ${FlacNativeBridge.lastError()}")
        }
        nativeHandle.set(handle)

        val info = FlacNativeBridge.getSourceInfo(handle)
        if (info == null) {
            // Mirror FlacPcmSource.open: self-release before throw to prevent handle leak
            // when the caller abandons this object without calling close().
            val err = FlacNativeBridge.lastError()
            FlacNativeBridge.close(handle)
            nativeHandle.set(0L)
            throw IllegalStateException("FLAC stream info missing (integer): $err")
        }

        _sampleRateHz = info.sampleRate
        _channelCount = info.channels
        _bitDepth = info.bitDepth.takeIf { it > 0 } ?: 16
        _bytesPerSample = when {
            _bitDepth <= 8  -> 1
            _bitDepth <= 16 -> 2
            _bitDepth <= 24 -> 3
            else            -> 4
        }
        _totalSamples = info.totalSamples

        Log.i(
            TAG, "Opened (integer): $sourceDescription rate=$_sampleRateHz ch=$_channelCount " +
                "bits=$_bitDepth bps=$_bytesPerSample totalSamples=$_totalSamples"
        )
    }

    override fun readBytes(target: ByteArray, requestedFrames: Int): Int {
        if (_isExhausted || nativeHandle.get() == 0L) return 0

        val bpf = _channelCount * _bytesPerSample
        var framesWritten = 0

        // First, drain any pending leftover from a previous native read that returned more
        // frames than requested (verbatim from sacred FlacIntegerPcmSource).
        if (pendingFrames > 0) {
            val framesToCopy = minOf(pendingFrames, requestedFrames)
            val bytesToCopy = framesToCopy * bpf
            val buf = pendingBuffer!!
            System.arraycopy(buf, pendingOffsetBytes, target, 0, bytesToCopy)
            framesWritten = framesToCopy
            pendingOffsetBytes += bytesToCopy
            pendingFrames -= framesToCopy
            if (pendingFrames == 0) {
                pendingBuffer = null
                pendingOffsetBytes = 0
            }
        }

        // Read from native until we have enough frames or hit EOS
        while (framesWritten < requestedFrames && !_isExhausted) {
            val remaining = requestedFrames - framesWritten
            val result = FlacNativeBridge.readFramesInteger(nativeHandle.get(), remaining)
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
            val bytesToCopy = framesToCopy * bpf
            System.arraycopy(
                result.pcmBytes, 0,
                target, framesWritten * bpf,
                bytesToCopy
            )
            framesWritten += framesToCopy

            // Store leftover if native returned more frames than requested
            if (framesToCopy < available) {
                pendingBuffer = result.pcmBytes
                pendingOffsetBytes = bytesToCopy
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
     * Seek to [framePosition] in source-domain frames.
     *
     * Converts frames to microseconds for the native FLAC decoder, flushes any pending
     * leftover buffer, and clears the exhausted flag so reads resume from the new position.
     *
     * Rate-equality is an eligibility precondition for integer passthrough, so
     * [com.voxmachinaaudio.player.heretical.session.HereticalSeekMath.outputToSource]
     * is the identity on this path — the caller may pass output-domain frames directly.
     */
    override fun seekTo(framePosition: Long) {
        val handle = nativeHandle.get()
        if (handle == 0L) return
        val positionUs = if (_sampleRateHz > 0) {
            framePosition * 1_000_000L / _sampleRateHz
        } else 0L
        val success = FlacNativeBridge.seekToUs(handle, positionUs)
        if (success) {
            // Clear pending leftover — stale pre-seek data must not be delivered
            pendingBuffer = null
            pendingOffsetBytes = 0
            pendingFrames = 0
            // Reset exhausted flag — new position may have data
            _isExhausted = false
            framesDelivered = framePosition
            Log.i(TAG, "Seek (integer) to frame $framePosition (${positionUs}us) — success")
        } else {
            Log.w(TAG, "Seek (integer) to frame $framePosition failed: ${FlacNativeBridge.lastError()}")
        }
    }

    override fun close() {
        val handle = nativeHandle.getAndSet(0L)
        if (handle != 0L) {
            FlacNativeBridge.close(handle)
        }
        pendingBuffer = null
        pendingOffsetBytes = 0
        pendingFrames = 0
    }

    private fun openDetachedReadFd(uri: Uri): Int {
        // Heretical path: content:// only (SAF-granted URIs — mirrors FlacPcmSource).
        val descriptor = context.contentResolver.openFileDescriptor(uri, "r")
            ?: throw IllegalStateException("FLAC content descriptor unavailable (integer): $uri")
        return descriptor.detachFd()
    }
}
