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
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/**
 * Integer bypass [SeekablePcmByteSource] backed by native libFLAC decoder.
 *
 * Parallel to [FlacPcmSource] for the integer bypass pipeline. Calls
 * [FlacNativeBridge.readFramesInteger] instead of [FlacNativeBridge.readFrames],
 * producing raw PCM bytes at source bit depth with no float conversion.
 *
 * Used exclusively in [com.voxmachinaaudio.player.audio.source.PipelineDomain.INTEGER_PASSTHROUGH]
 * sessions. libFLAC delivers right-justified int32 samples; the native
 * WriteCallback packs them to source bit depth LE bytes.
 */
class FlacIntegerPcmSource(
    private val context: Context,
    private val uri: Uri,
    private val sourceDescription: String = uri.lastPathSegment ?: uri.toString(),
) : SeekablePcmByteSource {

    companion object {
        private const val TAG = "FlacIntegerPcmSource"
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

    val totalSamples: Long get() = _totalSamples

    /**
     * Open the FLAC source. Must be called before [readBytes].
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
            ?: throw IllegalStateException(
                "FLAC stream info missing: ${FlacNativeBridge.lastError()}"
            )

        _sampleRateHz = info.sampleRate
        _channelCount = info.channels
        _bitDepth = info.bitDepth.takeIf { it > 0 } ?: 16
        _bytesPerSample = when {
            _bitDepth <= 8 -> 1
            _bitDepth <= 16 -> 2
            _bitDepth <= 24 -> 3
            else -> 4
        }
        _totalSamples = info.totalSamples

        Log.i(
            TAG, "Opened: $sourceDescription rate=$_sampleRateHz ch=$_channelCount " +
                "bits=$_bitDepth bps=$_bytesPerSample totalSamples=$_totalSamples"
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
            val result = FlacNativeBridge.readFramesInteger(nativeHandle.get(), remaining)
            if (result == null) {
                // Native decode error with no result at all — degrade to clean EOS
                // rather than returning 0 frames with the exhausted latch unset,
                // which would read as transient starvation and poll forever.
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

            // Store leftover if native returned more than we needed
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

    override fun seekTo(framePosition: Long) {
        val handle = nativeHandle.get()
        if (handle == 0L) return
        val positionUs = if (_sampleRateHz > 0) {
            framePosition * 1_000_000L / _sampleRateHz
        } else 0L
        val success = FlacNativeBridge.seekToUs(handle, positionUs)
        // Clear pending leftover and the exhausted latch on BOTH outcomes.
        // On failure the native side has flushed the decoder back to
        // SEARCH_FOR_FRAME_SYNC, so the next read resumes from a known-good
        // decoder state — but that is NOT a promise of more audio. The read
        // then resolves to exactly one of two lawful terminal outcomes:
        //   (a) the decoder re-syncs forward and delivers real audio, OR
        //   (b) it finds nothing further and degrades to a clean, latched
        //       _isExhausted — lawful, explicit EOS (charter.D3).
        // It never stalls at 0-frames-with-_isExhausted-unset. Clearing the
        // pre-seek pendingBuffer prevents draining stale pre-seek audio;
        // clearing _isExhausted lets a genuine re-sync (branch a) resume on the
        // next read. The position label (framesDelivered) is best-effort in
        // both cases.
        pendingBuffer = null
        pendingOffsetBytes = 0
        pendingFrames = 0
        _isExhausted = false
        framesDelivered = framePosition
        if (success) {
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
        pendingOffsetBytes = 0
        pendingFrames = 0
    }

    private fun openDetachedReadFd(uri: Uri): Int {
        val scheme = uri.scheme?.lowercase(Locale.ROOT)
        val descriptor = when (scheme) {
            null, "", "file" -> {
                val filePath = uri.path
                    ?: throw IllegalStateException("FLAC file path missing")
                val file = File(filePath)
                if (!file.exists()) {
                    throw IllegalStateException("FLAC file not found: $filePath")
                }
                ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            }
            "content" -> {
                context.contentResolver.openFileDescriptor(uri, "r")
                    ?: throw IllegalStateException("FLAC content descriptor unavailable")
            }
            else -> throw IllegalStateException("Unsupported URI scheme: $scheme")
        }
        return descriptor.detachFd()
    }
}
