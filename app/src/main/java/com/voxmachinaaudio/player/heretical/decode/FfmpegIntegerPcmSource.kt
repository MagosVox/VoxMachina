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

// MIRROR: copied from audio/decode/FfmpegIntegerPcmSource.kt per charter.H1.
// Diff on DSP/transport changes.
// HERETICAL DELTA:
//   - package is heretical.decode
//   - implements heretical.source.SeekablePcmByteSource (not audio.source.SeekablePcmByteSource)
//   - uses heretical.decode.FfmpegNativeBridge.readFramesInteger + FfmpegNativeIntegerReadResult
//     (forked symbols — two heretical JNI entry points in ffmpeg_decoder_jni.cpp)
//   - openDetachedReadFd uses content:// only (mirrors heretical.decode.FlacIntegerPcmSource pattern;
//     the heretical pipeline only sees SAF-granted content:// URIs)
//   - SELF-RELEASE-ON-GETSOURCEINFO-FAILURE: when FfmpegNativeBridge.getSourceInfo() returns null
//     after a successful openFromFd(), open() closes the native handle via FfmpegNativeBridge.close()
//     before throwing. Mirrors the FlacIntegerPcmSource heretical pattern — prevents handle leak
//     when the caller abandons the object without calling close(). The sacred original
//     (audio/decode/FfmpegIntegerPcmSource.kt) does NOT implement this pattern; do NOT revert.
//   - No audio.* or engine.* imports (charter.H1)
package com.voxmachinaaudio.player.heretical.decode

import android.content.Context
import android.net.Uri
import android.util.Log
import com.voxmachinaaudio.player.heretical.source.SeekablePcmByteSource
import com.voxmachinaaudio.player.common.DecodeEndWitness
import java.util.concurrent.atomic.AtomicLong

/**
 * Integer bypass [SeekablePcmByteSource] backed by the native FFmpeg decoder —
 * heretical integer passthrough pipeline.
 *
 * Mirrors [com.voxmachinaaudio.player.audio.decode.FfmpegIntegerPcmSource] with:
 * - Package is `heretical.decode`
 * - Implements [SeekablePcmByteSource] (heretical source contract)
 * - Uses [FfmpegNativeBridge.readFramesInteger] from `heretical.decode`
 * - `openDetachedReadFd` accepts content:// only (mirrors [FlacIntegerPcmSource])
 * - SELF-RELEASE-ON-GETSOURCEINFO-FAILURE (see header)
 *
 * Only available for codecs whose first decoded frame is integer PCM (ALAC, WAV, AIFF,
 * WavPack, wmalossless, TrueHD, MLP, DTS-HD MA). Float-native codecs (MP3, AAC, Vorbis,
 * Opus) are rejected: [open]
 * checks [FfmpegNativeBridge.isIntegerEligible] and throws [IllegalStateException]
 * if the codec is not integer-eligible.
 *
 * FFmpeg delivers integer samples at source bit depth; the native path packs them to
 * little-endian bytes at the declared [bytesPerSample] stride. No float conversion
 * occurs anywhere in this path — this is the untouched passthrough source.
 *
 * ## FD ownership
 *
 * Mirrors [FfmpegNativeBridge] KDoc contract exactly: native owns the FD after
 * [FfmpegNativeBridge.openFromFd] enters C++. Kotlin MUST NOT touch the FD after
 * `detachFd()`. [close] releases the decoder handle via [FfmpegNativeBridge.close].
 *
 * ## Usage contract
 *
 * [open] must be called before [readBytes]. [open] throws on failure. [close] must
 * be called exactly once, after the last [readBytes] call, from the pacing thread's
 * `finally` block (via [HereticalIntegerByteSource.close]).
 *
 * Zero [engine.*] / [audio.*] imports (charter.H1).
 */
internal class FfmpegIntegerPcmSource(
    private val context: Context,
    private val uri: Uri,
    private val sourceDescription: String = uri.lastPathSegment ?: uri.toString(),
) : SeekablePcmByteSource, DecodeEndWitness {

    internal companion object {
        private const val TAG = "H.FfmpegIntPcmSource"
    }

    private val nativeHandle = AtomicLong(0L)
    private var _sampleRateHz: Int = 0
    private var _channelCount: Int = 0
    private var _bitDepth: Int = 0
    private var _bytesPerSample: Int = 0
    private var _isExhausted: Boolean = false
    private var _totalFrames: Long = 0L
    private var framesDelivered: Long = 0L

    // Stream metadata (settled at open)
    private var _codecName: String = ""
    private var _containerFormat: String = ""

    // Leftover buffer from native reads that exceeded the requested frame count
    private var pendingBuffer: ByteArray? = null
    private var pendingOffsetBytes: Int = 0
    private var pendingFrames: Int = 0

    override val sampleRateHz: Int get() = _sampleRateHz
    override val channelCount: Int get() = _channelCount
    override val bitDepth: Int get() = _bitDepth
    override val bytesPerSample: Int get() = _bytesPerSample
    override val isExhausted: Boolean get() = _isExhausted

    /** Read from the handle once, on the edge where the source becomes exhausted; cleared by a successful seek. */
    @Volatile private var _endedAtShapeChange: Boolean = false
    override val endedAtShapeChange: Boolean get() = _endedAtShapeChange

    val totalFrames: Long get() = _totalFrames
    val codecName: String get() = _codecName
    val containerFormat: String get() = _containerFormat

    /**
     * Open the FFmpeg source in integer mode. Must be called before [readBytes]. Throws on failure.
     *
     * Throws [IllegalStateException] if:
     * - FFmpeg native library not available
     * - File open fails
     * - Codec is not integer-eligible (float-native codecs — MP3, AAC, Vorbis, Opus)
     * - Stream info unavailable (handle released before throw — no leak)
     * - Bit depth unknown or zero (cannot prove an untouched passthrough without a known depth)
     *
     * On failure the native handle is guaranteed to be released before the exception
     * propagates — mirrors the [FlacIntegerPcmSource] self-release-on-info-failure pattern.
     */
    fun open() {
        if (!FfmpegNativeBridge.isAvailable()) {
            throw IllegalStateException(
                "FFmpeg native library not available: ${FfmpegNativeBridge.lastError()}"
            )
        }

        val fd = openDetachedReadFd(uri)
        val handle = FfmpegNativeBridge.openFromFd(fd)
        if (handle == 0L) {
            throw IllegalStateException("FFmpeg open (integer) failed: ${FfmpegNativeBridge.lastError()}")
        }

        // Eligibility guard: reject float-native codecs before reading stream info.
        // The float decoder (FfmpegPcmSource) already queried isIntegerEligible on its
        // own handle — this is the integer source's own independent check on its handle.
        if (!FfmpegNativeBridge.isIntegerEligible(handle)) {
            FfmpegNativeBridge.close(handle)
            throw IllegalStateException(
                "FFmpeg codec is not integer-eligible (float-native codec) — integer passthrough refused"
            )
        }

        nativeHandle.set(handle)

        val info = FfmpegNativeBridge.getSourceInfo(handle)
        if (info == null) {
            // Self-release before throw — mirrors FlacIntegerPcmSource open() heretical delta.
            val err = FfmpegNativeBridge.lastError()
            FfmpegNativeBridge.close(handle)
            nativeHandle.set(0L)
            throw IllegalStateException("FFmpeg stream info missing (integer): $err")
        }

        _sampleRateHz = info.sampleRate
        _channelCount = info.channels
        _bitDepth = info.bitDepth
        // Untouched passthrough requires a provable bit depth. Zero = unknown = hard reject.
        if (_bitDepth <= 0) {
            FfmpegNativeBridge.close(handle)
            nativeHandle.set(0L)
            throw IllegalStateException(
                "Cannot prove bit-perfect: bit depth unknown for codec ${info.codecName}"
            )
        }
        // bytesPerSample is the real packing stride — not bitDepth/8 (a 20-bit codec packs
        // 3 bytes per sample in S24_3LE though 20/8 = 2). Ladder mirrors FlacIntegerPcmSource.
        _bytesPerSample = when {
            _bitDepth <= 8  -> 1
            _bitDepth <= 16 -> 2
            _bitDepth <= 24 -> 3
            else            -> 4
        }
        _totalFrames = info.totalFrames
        _codecName = info.codecName
        _containerFormat = info.containerFormat

        Log.i(
            TAG, "Opened (integer): $sourceDescription codec=$_codecName " +
                "container=$_containerFormat rate=$_sampleRateHz ch=$_channelCount " +
                "bits=$_bitDepth bps=$_bytesPerSample frames=$_totalFrames"
        )
    }

    override fun readBytes(target: ByteArray, requestedFrames: Int): Int {
        if (_isExhausted || nativeHandle.get() == 0L) return 0

        val bpf = _channelCount * _bytesPerSample
        var framesWritten = 0

        // First, drain any pending leftover from a previous native read that returned more
        // frames than requested (verbatim from sacred FfmpegIntegerPcmSource and heretical
        // FlacIntegerPcmSource).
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
            val result = FfmpegNativeBridge.readFramesInteger(nativeHandle.get(), remaining)
                ?: break // native error

            if (result.endOfStream && result.frameCount <= 0) {
                markExhausted()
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
                    markExhausted()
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
     * Rate-equality is a passthrough precondition, so the caller may pass output-domain
     * frames directly (outputToSource is the identity on this path).
     */
    override fun seekTo(framePosition: Long) {
        val handle = nativeHandle.get()
        if (handle == 0L) return
        val clamped = framePosition.coerceIn(0, _totalFrames.takeIf { it > 0 } ?: Long.MAX_VALUE)
        val success = FfmpegNativeBridge.seekToFrame(handle, clamped)
        if (success) {
            // Clear pending leftover — stale pre-seek data must not be delivered
            pendingBuffer = null
            pendingOffsetBytes = 0
            pendingFrames = 0
            // Reset exhausted flag — new position may have data
            _isExhausted = false
            _endedAtShapeChange = false
            framesDelivered = clamped
            Log.i(TAG, "Seek (integer) to frame $clamped — success")
        } else {
            Log.w(TAG, "Seek (integer) to frame $clamped failed: ${FfmpegNativeBridge.lastError()}")
        }
    }

    /** Latches the end of stream and reads the handle's end reason once, on that edge. */
    private fun markExhausted() {
        _endedAtShapeChange =
            FfmpegNativeBridge.endReason(nativeHandle.get()) == FfmpegNativeBridge.END_REASON_SHAPE_CHANGED
        _isExhausted = true
    }

    override fun close() {
        val handle = nativeHandle.getAndSet(0L)
        if (handle != 0L) {
            FfmpegNativeBridge.close(handle)
        }
        pendingBuffer = null
        pendingOffsetBytes = 0
        pendingFrames = 0
    }

    private fun openDetachedReadFd(uri: Uri): Int {
        // Heretical path: content:// only (SAF-granted URIs — mirrors FlacIntegerPcmSource).
        val descriptor = context.contentResolver.openFileDescriptor(uri, "r")
            ?: throw IllegalStateException("FFmpeg content descriptor unavailable (integer): $uri")
        return descriptor.detachFd()
    }
}
