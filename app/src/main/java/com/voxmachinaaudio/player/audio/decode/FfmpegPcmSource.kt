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
import com.voxmachinaaudio.player.common.SampleEncoding
import com.voxmachinaaudio.player.common.stateEncoding
import com.voxmachinaaudio.player.common.DecodeEndWitness
import java.util.concurrent.atomic.AtomicLong

/**
 * [PcmFloatSource] backed by the native FFmpeg software decoder.
 *
 * Opens any supported audio file via file descriptor, decodes through
 * [FfmpegNativeBridge], and serves interleaved float32 PCM via [readInterleaved].
 *
 * Rule: FFmpeg is decode-only. swresample performs format conversion
 * only — no rate change, no remix, no gain, no dither, no amplitude
 * normalization. Float32 is the authoritative render domain.
 *
 * FD ownership: [open] calls [ParcelFileDescriptor.detachFd] which transfers
 * the FD to the native layer. See [FfmpegNativeBridge] KDoc for the full
 * FD-ownership contract (normal path + pre-entry VM-throwable reclaim).
 *
 * Mirrors [FlacPcmSource] structurally — synchronous decode on caller's
 * thread, pending buffer for leftover frames, identical seek doctrine.
 */
class FfmpegPcmSource(
    private val context: Context,
    private val uri: Uri,
    private val sourceDescription: String = uri.lastPathSegment ?: uri.toString(),
) : SeekablePcmSource, DecodeEndWitness {

    companion object {
        private const val TAG = "FfmpegPcmSource"
    }

    private val nativeHandle = AtomicLong(0L)
    private var _sampleRateHz: Int = 0
    private var _channelCount: Int = 0
    private var _sourceBitDepth: Int = 0
    private var _isExhausted: Boolean = false

    /** One-shot latch: the native-error line is logged once per source instance. */
    private val nativeErrorLogged = java.util.concurrent.atomic.AtomicBoolean(false)
    private var _totalFrames: Long = 0L
    private var framesDelivered: Long = 0L

    // Stream metadata from FFmpeg (settled at open — Law T4)
    private var _codecName: String = ""
    private var _containerFormat: String = ""
    private var _durationUs: Long = 0L
    private var _initialPadding: Int = 0
    private var _trailingPadding: Int = 0
    private var _bitrateBps: Int = 0
    private var _replayGain: ReplayGainTags? = null
    private var _sampleEncoding: SampleEncoding? = null

    // Leftover buffer from native reads that exceeded the requested frame count
    private var pendingBuffer: FloatArray? = null
    private var pendingOffset: Int = 0
    private var pendingFrames: Int = 0

    override val sampleRateHz: Int get() = _sampleRateHz
    override val channelCount: Int get() = _channelCount
    override val sourceBitDepth: Int get() = _sourceBitDepth
    override val isExhausted: Boolean get() = _isExhausted

    /** Read from the handle once, on the edge where the source becomes exhausted; cleared by a successful seek. */
    @Volatile private var _endedAtShapeChange: Boolean = false
    override val endedAtShapeChange: Boolean get() = _endedAtShapeChange

    val totalFrames: Long get() = _totalFrames
    val codecName: String get() = _codecName

    /** The codec profile FFmpeg read at open ([FfmpegNativeSourceInfo.profile]); settled at open. */
    val profile: Int get() = _profile
    private var _profile: Int = FfmpegNativeSourceInfo.PROFILE_UNKNOWN
    val containerFormat: String get() = _containerFormat
    val durationUs: Long get() = _durationUs
    val bitrateBps: Int get() = _bitrateBps

    /**
     * ReplayGain tags probed from the FFmpeg format-level metadata dict.
     * Null if no tags were present, the native parse failed, or the codec is Opus
     * (FFmpeg applies Opus output_gain automatically; C++ gate prevents double-application).
     * Settled at [open] time (Law T4 analogue for RG).
     */
    val replayGain: ReplayGainTags? get() = _replayGain

    /**
     * Sample encoding (integer or float) of the live decode, for the Pipeline Peek's Format row.
     * Settled at [open]: [FfmpegNativeBridge.isIntegerEligible] is read once on the open handle,
     * after [FfmpegNativeBridge.getSourceInfo], and classed with the container and codec names by
     * [stateEncoding]. Null when unwitnessed (any source other than WAV, WavPack or AIFF, or an
     * unclassifiable codec). See [SampleEncoding].
     */
    val sampleEncoding: SampleEncoding? get() = _sampleEncoding

    /**
     * Open the FFmpeg source. Must be called before [readInterleaved].
     *
     * Admission rejection: if channel count > 2, throws [IllegalStateException]
     * right after the native open (which decodes the first frame to settle the shape).
     * Surfaced to user via existing error bubble.
     *
     * FD ownership: detachFd() transfers the FD to native.
     * See [FfmpegNativeBridge] KDoc for the full FD-ownership contract
     * (normal path + pre-entry VM-throwable reclaim).
     */
    fun open() {
        if (!FfmpegNativeBridge.isAvailable()) {
            throw IllegalStateException(
                "FFmpeg native library not available: ${FfmpegNativeBridge.lastError()}"
            )
        }

        // FD acquisition: ContentResolver → detachFd → native ownership
        val fd = openDetachedReadFd(uri)
        val handle = FfmpegNativeBridge.openFromFd(fd)
        // Native owns the FD after nativeOpenFromFd enters C++; the bridge
        // reclaims on the pre-entry VM-throwable path. See FfmpegNativeBridge KDoc.
        if (handle == 0L) {
            throw IllegalStateException("FFmpeg open failed: ${FfmpegNativeBridge.lastError()}")
        }
        nativeHandle.set(handle)

        val info = FfmpegNativeBridge.getSourceInfo(handle)
            ?: throw IllegalStateException(
                "FFmpeg stream info missing: ${FfmpegNativeBridge.lastError()}"
            )

        // Admission rejection: stereo-only, right after the open (whose first decoded frame settled the shape)
        if (info.channels > 2) {
            FfmpegNativeBridge.close(handle)
            nativeHandle.set(0L)
            throw IllegalStateException(
                "Unsupported: ${info.channels} channels (stereo only)"
            )
        }

        _sampleRateHz = info.sampleRate
        _channelCount = info.channels
        _sourceBitDepth = info.bitDepth.takeIf { it > 0 } ?: 0
        _totalFrames = info.totalFrames
        _codecName = info.codecName
        _profile = info.profile
        _containerFormat = info.containerFormat
        _durationUs = info.durationUs
        _initialPadding = info.initialPadding
        _trailingPadding = info.trailingPadding
        _bitrateBps = info.bitrateBps
        _replayGain = ReplayGainTagParser.fromNativeFloats(
            trackGain = info.rgTrackGainDb,
            albumGain = info.rgAlbumGainDb,
            trackPeak = info.rgTrackPeakLinear,
            albumPeak = info.rgAlbumPeakLinear,
        )
        // One read on the live, successfully opened handle (a zero handle threw above).
        _sampleEncoding = stateEncoding(
            containerFormat = _containerFormat,
            codecName = _codecName,
            integerEligible = FfmpegNativeBridge.isIntegerEligible(handle),
        )

        Log.i(
            TAG, "Opened: $sourceDescription codec=$_codecName " +
                "container=$_containerFormat rate=$_sampleRateHz ch=$_channelCount " +
                "bits=$_sourceBitDepth frames=$_totalFrames " +
                "pad_in=$_initialPadding pad_out=$_trailingPadding rg=${_replayGain != null}"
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
            val result = FfmpegNativeBridge.readFrames(nativeHandle.get(), remaining)
            if (result == null) {
                // Native error. The producer retries this read every ~1 ms, so a persistent error is logged once per
                // source instance (one-shot latch), and lastError() (a JNI call; thread-local, read-and-consume) is
                // read only inside the latch, on this thread, so the retry loop pays no JNI call. Log only.
                if (nativeErrorLogged.compareAndSet(false, true)) {
                    Log.w(TAG, "Native read error on $sourceDescription: ${FfmpegNativeBridge.lastError()}")
                }
                break
            }

            if (result.endOfStream && result.frameCount <= 0) {
                markExhausted()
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
                    markExhausted()
                }
                break
            }
        }

        framesDelivered += framesWritten
        return framesWritten
    }

    /**
     * Seek to [framePosition]. Calls native seekToFrame which performs:
     * 1. av_seek_frame(AVSEEK_FLAG_BACKWARD) to keyframe at or before target
     * 2. avcodec_flush_buffers() to flush decoder state
     * 3. Post-seek frame discard target set (frames before target are discarded)
     *
     * Kotlin side:
     * 4. Clear pending buffer (stale pre-seek data)
     * 5. Reset isExhausted
     * 6. Set framesDelivered = framePosition
     *
     * BufferedSourcePipeline has already flushed PcmFloatBuffer before calling us.
     */
    override fun seekTo(framePosition: Long) {
        val handle = nativeHandle.get()
        if (handle == 0L) return
        // No clamp when the total is unknown (a raw TrueHD/MLP stream states none).
        val clamped = framePosition.coerceIn(0, _totalFrames.takeIf { it > 0 } ?: Long.MAX_VALUE)
        val success = FfmpegNativeBridge.seekToFrame(handle, clamped)
        if (success) {
            // Clear pending leftover — stale pre-seek data
            pendingBuffer = null
            pendingOffset = 0
            pendingFrames = 0
            // Reset exhausted flag — new position may have data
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
            // nativeClose frees FFmpeg contexts + calls ::close(fd)
            FfmpegNativeBridge.close(handle)
        }
        pendingBuffer = null
        pendingOffset = 0
        pendingFrames = 0
    }

    private fun openDetachedReadFd(uri: Uri): Int {
        // content:// is the only supported scheme now.
        val descriptor = context.contentResolver.openFileDescriptor(uri, "r")
            ?: throw IllegalStateException("Content descriptor unavailable: $uri")
        // detachFd() transfers ownership — native layer will close the FD
        return descriptor.detachFd()
    }
}
