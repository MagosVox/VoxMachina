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

// MIRROR: copied from audio/decode/FfmpegPcmSource.kt per charter.H1.
// Diff on DSP/transport changes.
// HERETICAL DELTA:
//   - package is heretical.decode
//   - implements heretical.source.SeekablePcmSource (not audio.source.SeekablePcmSource)
//   - uses heretical.decode.FfmpegNativeBridge (not audio.decode.FfmpegNativeBridge)
//   - ReplayGainTagParser is NOT imported (audio.diagnostics is forbidden); the heretical
//     path surfaces RG as plain Float primitives (NaN sentinel = absent) via the four
//     rgTrackGainDb / rgTrackPeakLinear / rgAlbumGainDb / rgAlbumPeakLinear properties
//     captured at open() time. The service boundary converts these to a scalar.
//     isOpus is derived from codecName at open() — no new field needed (belt-and-suspenders
//     alongside the native NaN gate in ffmpeg_decoder_wrapper.cpp).
//   - No audio.* or engine.* imports anywhere.
// RG floats are surfaced as primitives at open() time.
//   - DIVERGENCE 1 (multichannel): the engine FfmpegPcmSource REJECTS channels > 2 at open.
//     The heretical copy REMOVES that rejection — the heretical path decodes any channel count
//     so that the downstream conformChannels() call in HereticalSessionFactory.buildAudioSource()
//     can downmix 5.1 / 3.0 → stereo. channelCount reflects the channel count the decoder delivers:
//     the source's own, except a multichannel TrueHD or MLP stream that inscribes a stereo
//     presentation, which the shared native open decodes as that presentation's two channels
//   - DIVERGENCE 2 (integer path): this float source uses readFrames exclusively and remains
//     float-domain. This class also has isIntegerEligible() (delegating to the bridge)
//     so buildAudioSource can probe integer eligibility without opening a second decoder handle.
//   - No audio.* or engine.* imports anywhere.
package com.voxmachinaaudio.player.heretical.decode

import android.content.Context
import android.net.Uri
import android.util.Log
import com.voxmachinaaudio.player.heretical.source.SeekablePcmSource
import com.voxmachinaaudio.player.common.DecodeEndWitness
import java.util.concurrent.atomic.AtomicLong

/**
 * [SeekablePcmSource] backed by the native FFmpeg software decoder — heretical decode path.
 *
 * Opens any supported audio file via file descriptor, decodes through [FfmpegNativeBridge],
 * and serves interleaved float32 PCM via [readInterleaved].
 *
 * Mirrors [com.voxmachinaaudio.player.audio.decode.FfmpegPcmSource] with:
 * - Package is `heretical.decode`
 * - Implements [com.voxmachinaaudio.player.heretical.source.SeekablePcmSource]
 * - Uses [FfmpegNativeBridge] from `heretical.decode`
 * - ReplayGain is surfaced as plain [Float] primitives ([Float.NaN] = tag absent) at [open] time.
 *   The service boundary (outside the seal) converts them to a scalar. `isOpus` is derived
 *   from [codecName] at open() — no new field. No `audio.*` types cross the heretical seal.
 *
 * ## Multichannel divergence
 *
 * The engine's `FfmpegPcmSource` rejects channel counts > 2 at open — it feeds the DAC
 * directly, which only accepts stereo. The heretical copy deliberately OMITS that rejection:
 * the heretical decode pipeline's [conformChannels] step (in HereticalSessionFactory.buildAudioSource)
 * downmixes 5.1 / 3.0 → stereo AFTER decode. If this source rejected multichannel, conformChannels
 * could never receive it. [channelCount] therefore exposes the channel count the decoder delivers:
 * the source's own, except a multichannel TrueHD or MLP stream that inscribes a stereo presentation,
 * which the shared native open decodes as that presentation's two channels.
 *
 * ## Integer path
 *
 * This source is always float-domain — [FfmpegNativeBridge.readFrames] is the only read
 * method called here. [isIntegerEligible] probes whether the opened codec
 * is integer-native (ALAC, WAV, AIFF, WavPack) or float-native (MP3, AAC, Vorbis, Opus).
 * The untouched integer passthrough path uses the separate [FfmpegIntegerPcmSource].
 *
 * Rule: FFmpeg is decode-only. swresample performs format conversion
 * only — no rate change, no remix, no gain, no dither, no amplitude normalization.
 */
class FfmpegPcmSource(
    private val context: Context,
    private val uri: Uri,
    private val sourceDescription: String = uri.lastPathSegment ?: uri.toString(),
) : SeekablePcmSource, DecodeEndWitness {

    companion object {
        private const val TAG = "H.FfmpegPcmSource"
    }

    private val nativeHandle = AtomicLong(0L)
    private var _sampleRateHz: Int = 0
    private var _channelCount: Int = 0
    private var _sourceBitDepth: Int = 0
    private var _isExhausted: Boolean = false
    private var _totalFrames: Long = 0L
    private var framesDelivered: Long = 0L

    // Stream metadata from FFmpeg (settled at open — Law T4)
    private var _codecName: String = ""
    private var _containerFormat: String = ""
    private var _durationUs: Long = 0L
    private var _initialPadding: Int = 0
    private var _trailingPadding: Int = 0
    private var _bitrateBps: Int = 0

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

    // ── ReplayGain primitives ────────────────────────────────────────
    // Sourced from FfmpegNativeSourceInfo at open() time. [Float.NaN] = tag absent or malformed.
    // Opus: native NaN-gates all four fields (ffmpeg_decoder_wrapper.cpp); isOpus belt-suspenders.
    // The service boundary calls ReplayGainTagParser.fromNativeFloats + ReplayGainScalar.compute.
    // No audio.* types cross the heretical seal here.
    /** Track gain in dB. [Float.NaN] if tag absent, malformed, or Opus codec. Settled at [open]. */
    var rgTrackGainDb: Float = Float.NaN
        private set
    /** Track peak (linear). [Float.NaN] if tag absent, malformed, or Opus codec. Settled at [open]. */
    var rgTrackPeakLinear: Float = Float.NaN
        private set
    /** Album gain in dB. [Float.NaN] if tag absent, malformed, or Opus codec. Settled at [open]. */
    var rgAlbumGainDb: Float = Float.NaN
        private set
    /** Album peak (linear). [Float.NaN] if tag absent, malformed, or Opus codec. Settled at [open]. */
    var rgAlbumPeakLinear: Float = Float.NaN
        private set
    /**
     * True when this source decodes an Opus file. Derived from [codecName] at [open] time.
     * Belt-and-suspenders alongside the native NaN gate in
     * ffmpeg_decoder_wrapper.cpp. Passed to the service boundary so [ReplayGainScalar.compute]
     * skips RG application (FFmpeg already applied output_gain per RFC 7845).
     */
    var isOpus: Boolean = false
        private set

    /**
     * Query whether this decoder yields integer-native PCM (e.g. ALAC, WAV, AIFF, WavPack).
     *
     * Must be called after [open] has succeeded. Returns false on any failure or if the
     * codec is float-native (MP3, AAC, Vorbis, Opus), so false is not proof of float; the
     * WavPack encoding is read only from a live opened source.
     *
     * The result is captured ONCE at open time by [buildAudioSource] and stored in
     * [AudioSourceResult.isIntegerEligibleDecoder]. The COMMIT confirm gate reads that field.
     * Do NOT call this method after the decoder has begun read operations — the result is
     * stable for the lifetime of an opened handle but calling it mid-stream is unnecessary.
     */
    fun isIntegerEligible(): Boolean =
        FfmpegNativeBridge.isIntegerEligible(nativeHandle.get())

    /**
     * Open the FFmpeg source. Must be called before [readInterleaved].
     *
     * ## Multichannel
     *
     * Unlike the engine's `FfmpegPcmSource`, this heretical copy does NOT reject channel
     * counts > 2. The heretical pipeline's [conformChannels] stage downmixes multichannel
     * sources to stereo downstream of this decode layer — it must receive the raw source
     * channel count to do so. The [channelCount] property reflects the actual decoded
     * channel count from the container.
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
        if (info == null) {
            // handle is already live but stream-info read failed. The
            // resolver's catch abandons this object without calling close(), so open() must
            // release the decoder itself before throwing — otherwise the native
            // FfmpegDecoderWrapper leaks until process death. Capture the error first;
            // close() may reset thread-local error state.
            val err = FfmpegNativeBridge.lastError()
            FfmpegNativeBridge.close(handle)
            nativeHandle.set(0L)
            throw IllegalStateException("FFmpeg stream info missing: $err")
        }

        // NOTE: No channel-count rejection here — see class KDoc. The heretical path decodes
        // any channel count so that conformChannels() can downmix multichannel sources
        // to stereo. The engine copy rejects channels > 2 because it drives the DAC directly.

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

        // Capture RG floats from the native info struct.
        // NaN sentinel contract: native already NaN-gates Opus (ffmpeg_decoder_wrapper.cpp:451).
        rgTrackGainDb = info.rgTrackGainDb
        rgTrackPeakLinear = info.rgTrackPeakLinear
        rgAlbumGainDb = info.rgAlbumGainDb
        rgAlbumPeakLinear = info.rgAlbumPeakLinear
        // isOpus: derived from codecName (no new field). Belt-and-suspenders alongside native NaN gate.
        isOpus = info.codecName.equals("opus", ignoreCase = true)

        Log.i(
            TAG, "Opened: $sourceDescription codec=$_codecName " +
                "container=$_containerFormat rate=$_sampleRateHz ch=$_channelCount " +
                "bits=$_sourceBitDepth frames=$_totalFrames " +
                "pad_in=$_initialPadding pad_out=$_trailingPadding"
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
                ?: break // native error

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
        // content:// is the only supported scheme.
        val descriptor = context.contentResolver.openFileDescriptor(uri, "r")
            ?: throw IllegalStateException("Content descriptor unavailable: $uri")
        // detachFd() transfers ownership — native layer will close the FD
        return descriptor.detachFd()
    }
}
