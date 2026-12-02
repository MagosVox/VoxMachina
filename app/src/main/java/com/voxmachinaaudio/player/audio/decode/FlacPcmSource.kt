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
import android.util.Log
import com.voxmachinaaudio.player.audio.PcmFloatSource
import com.voxmachinaaudio.player.audio.diagnostics.ReplayGainTagParser
import com.voxmachinaaudio.player.audio.diagnostics.ReplayGainTags
import com.voxmachinaaudio.player.audio.source.SeekablePcmSource
import java.util.concurrent.atomic.AtomicLong

/**
 * [PcmFloatSource] backed by the native libFLAC software decoder.
 *
 * Opens a FLAC file via file descriptor, decodes through [FlacNativeBridge],
 * and serves interleaved float32 PCM via [readInterleaved].
 *
 * Synchronous decode on the caller's thread. libFLAC is pure C,
 * single-threaded, and fast. Wrapped by [BufferedSourcePipeline] which
 * provides the producer thread and ring buffer.
 *
 * No transport policy. No lifecycle management. No state machine.
 */
class FlacPcmSource(
    private val context: Context,
    private val uri: Uri,
    private val sourceDescription: String = uri.lastPathSegment ?: uri.toString(),
) : SeekablePcmSource {

    companion object {
        private const val TAG = "FlacPcmSource"
    }

    private val nativeHandle = AtomicLong(0L)
    private var _sampleRateHz: Int = 0
    private var _channelCount: Int = 0
    private var _sourceBitDepth: Int = 16
    private var _isExhausted: Boolean = false
    private var _totalSamples: Long = 0L
    private var _replayGain: ReplayGainTags? = null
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
     * ReplayGain tags probed from the FLAC Vorbis comment block.
     * Null if no tags were present or the native parse failed.
     * Settled at [open] time alongside stream info (Law T4 analogue for RG).
     */
    val replayGain: ReplayGainTags? get() = _replayGain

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
            ?: throw IllegalStateException(
                "FLAC stream info missing: ${FlacNativeBridge.lastError()}"
            )

        _sampleRateHz = info.sampleRate
        _channelCount = info.channels
        _sourceBitDepth = info.bitDepth.takeIf { it > 0 } ?: 16
        _totalSamples = info.totalSamples
        _replayGain = ReplayGainTagParser.fromNativeFloats(
            trackGain = info.rgTrackGainDb,
            albumGain = info.rgAlbumGainDb,
            trackPeak = info.rgTrackPeakLinear,
            albumPeak = info.rgAlbumPeakLinear,
        )

        Log.i(
            TAG, "Opened: $sourceDescription rate=$_sampleRateHz ch=$_channelCount " +
                "bits=$_sourceBitDepth totalSamples=$_totalSamples rg=${_replayGain != null}"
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
     *
     * Called from the pacing loop's seek gate via [onSeekRequested].
     * The caller is responsible for flushing any intermediate ring buffer.
     */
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
        pendingOffset = 0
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
        pendingOffset = 0
        pendingFrames = 0
    }

    private fun openDetachedReadFd(uri: Uri): Int {
        // content:// is the only supported scheme now —
        // the SAF walker emits document URIs, and MediaStore URIs are content://
        // by construction. No file:// path remains in the engine.
        val descriptor = context.contentResolver.openFileDescriptor(uri, "r")
            ?: throw IllegalStateException("FLAC content descriptor unavailable: $uri")
        return descriptor.detachFd()
    }
}
