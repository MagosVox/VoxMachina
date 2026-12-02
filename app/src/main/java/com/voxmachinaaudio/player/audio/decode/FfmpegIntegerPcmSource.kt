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

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.util.Log
import com.voxmachinaaudio.player.audio.source.SeekablePcmByteSource
import com.voxmachinaaudio.player.common.DecodeEndWitness
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/**
 * Integer bypass [SeekablePcmByteSource] backed by native FFmpeg decoder.
 *
 * Parallel to [FfmpegPcmSource] for the integer bypass pipeline. Calls
 * [FfmpegNativeBridge.readFramesInteger] instead of [FfmpegNativeBridge.readFrames],
 * producing raw PCM bytes at source bit depth with no float conversion.
 *
 * Only available for codecs whose first decoded frame is an integer sample format
 * (ALAC, WAV, AIFF, WavPack, wmalossless, TrueHD, MLP, DTS-HD MA). Float-native codecs
 * (MP3, AAC, Vorbis, Opus) are not eligible — [open] checks
 * [FfmpegNativeBridge.isIntegerEligible] and throws [IllegalStateException] if ineligible.
 *
 * FD ownership: see [FfmpegNativeBridge] KDoc for the full contract
 * (native owns the FD on the normal path; the bridge reclaims on the
 * pre-entry VM-throwable path via the `safeNative` `onError` hook).
 */
class FfmpegIntegerPcmSource(
    private val context: Context,
    private val uri: Uri,
    private val sourceDescription: String = uri.lastPathSegment ?: uri.toString(),
) : SeekablePcmByteSource, DecodeEndWitness {

    companion object {
        private const val TAG = "FfmpegIntegerPcmSrc"
    }

    private val nativeHandle = AtomicLong(0L)
    private var _sampleRateHz: Int = 0
    private var _channelCount: Int = 0
    private var _bitDepth: Int = 0
    private var _bytesPerSample: Int = 0
    private var _isExhausted: Boolean = false
    private var _totalFrames: Long = 0L
    private var framesDelivered: Long = 0L

    // Stream metadata (settled at open — Law T4)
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
     * Open the FFmpeg integer source. Must be called before [readBytes].
     *
     * Throws [IllegalStateException] if:
     * - FFmpeg library not available
     * - File open fails
     * - Channel count > 2 (stereo-only admission; a multichannel TrueHD or MLP stream that
     *   inscribes a stereo presentation opens as that presentation's two channels)
     * - Codec is not integer-eligible (float-native codecs)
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
            throw IllegalStateException("FFmpeg open failed: ${FfmpegNativeBridge.lastError()}")
        }

        // Check integer eligibility before anything else
        if (!FfmpegNativeBridge.isIntegerEligible(handle)) {
            FfmpegNativeBridge.close(handle)
            throw IllegalStateException(
                "FFmpeg codec is not integer-eligible (float-native codec)"
            )
        }

        nativeHandle.set(handle)

        val info = FfmpegNativeBridge.getSourceInfo(handle)
            ?: throw IllegalStateException(
                "FFmpeg stream info missing: ${FfmpegNativeBridge.lastError()}"
            )

        // Admission rejection: stereo-only
        if (info.channels > 2) {
            FfmpegNativeBridge.close(handle)
            nativeHandle.set(0L)
            throw IllegalStateException(
                "Unsupported: ${info.channels} channels (stereo only)"
            )
        }

        _sampleRateHz = info.sampleRate
        _channelCount = info.channels
        _bitDepth = info.bitDepth
        // BIT_PERFECT integer bypass requires provable bit depth.
        // Unknown bit depth (0) is a hard rejection — no guessing.
        if (_bitDepth <= 0) {
            FfmpegNativeBridge.close(handle)
            nativeHandle.set(0L)
            throw IllegalStateException(
                "Cannot prove bit-perfect: bit depth unknown for codec ${info.codecName}"
            )
        }
        _bytesPerSample = when {
            _bitDepth <= 8 -> 1
            _bitDepth <= 16 -> 2
            _bitDepth <= 24 -> 3
            else -> 4
        }
        _totalFrames = info.totalFrames
        _codecName = info.codecName
        _containerFormat = info.containerFormat

        Log.i(
            TAG, "Opened: $sourceDescription codec=$_codecName " +
                "container=$_containerFormat rate=$_sampleRateHz ch=$_channelCount " +
                "bits=$_bitDepth bps=$_bytesPerSample frames=$_totalFrames"
        )
    }

    override fun readBytes(target: ByteArray, requestedFrames: Int): Int {
        if (_isExhausted || nativeHandle.get() == 0L) return 0

        val bpf = _channelCount * _bytesPerSample
        var framesWritten = 0

        // First, drain any pending leftover from previous native read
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

            // Store leftover if native returned more than we needed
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

    override fun seekTo(framePosition: Long) {
        val handle = nativeHandle.get()
        if (handle == 0L) return
        // No clamp when the total is unknown (a raw TrueHD/MLP stream states none).
        val clamped = framePosition.coerceIn(0, _totalFrames.takeIf { it > 0 } ?: Long.MAX_VALUE)
        val success = FfmpegNativeBridge.seekToFrame(handle, clamped)
        if (success) {
            pendingBuffer = null
            pendingOffsetBytes = 0
            pendingFrames = 0
            _isExhausted = false
            _endedAtShapeChange = false
            framesDelivered = clamped
            Log.i(TAG, "Seek to frame $clamped — success")
        } else {
            Log.w(TAG, "Seek to frame $clamped failed: ${FfmpegNativeBridge.lastError()}")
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
        val scheme = uri.scheme?.lowercase(Locale.ROOT)
        val descriptor = when (scheme) {
            null, "", "file" -> {
                val filePath = uri.path
                    ?: throw IllegalStateException("File path missing")
                val file = File(filePath)
                if (!file.exists()) {
                    throw IllegalStateException("File not found: $filePath")
                }
                ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            }
            "content" -> {
                context.contentResolver.openFileDescriptor(uri, "r")
                    ?: throw IllegalStateException("Content descriptor unavailable")
            }
            else -> throw IllegalStateException("Unsupported URI scheme: $scheme")
        }
        return descriptor.detachFd()
    }
}
