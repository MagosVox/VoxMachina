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

package com.voxmachinaaudio.player.audio.source.network

import android.util.Log
import com.voxmachinaaudio.player.audio.decode.FfmpegNativeBridge
import com.voxmachinaaudio.player.audio.decode.FfmpegNativeSourceInfo
import com.voxmachinaaudio.player.audio.diagnostics.ReplayGainTagParser
import com.voxmachinaaudio.player.audio.diagnostics.ReplayGainTags
import com.voxmachinaaudio.player.audio.diagnostics.StreamChartaTags
import com.voxmachinaaudio.player.audio.source.ConcurrentCloseSafe
import com.voxmachinaaudio.player.audio.source.SeekablePcmSource
import com.voxmachinaaudio.player.common.SampleEncoding
import com.voxmachinaaudio.player.common.stateEncoding
import com.voxmachinaaudio.player.network.stream.NetworkInputStream
import com.voxmachinaaudio.player.network.stream.StreamHandleRegistry
import com.voxmachinaaudio.player.common.DecodeEndWitness
import java.util.concurrent.atomic.AtomicLong

/**
 * [SeekablePcmSource] backed by a [NetworkInputStream] decoded via the FFmpeg AVIO bridge.
 *
 * **Architecture:**
 * On [open], the [NetworkInputStream] is registered in [StreamHandleRegistry] to obtain
 * a numeric handle. The handle is passed to [FfmpegNativeBridge.openFromStream], which
 * allocates an FFmpeg AVIO context whose read/seek callbacks bounce back into Kotlin via
 * [com.voxmachinaaudio.player.network.stream.StreamHandleBridge]. Native never holds
 * a JNI global ref to the [NetworkInputStream]; native holds only the numeric handle.
 *
 * **Metadata extraction:**
 * All format and ReplayGain metadata is extracted by FFmpeg's [avformat_find_stream_info]
 * path (identical to the local-file FD path). No Kotlin-side FLAC parsing or prefix reads.
 *
 * **Teardown contract (transport-cancel FIRST):**
 * [close] always executes in this order:
 * 1. `networkInputStream.close()` — OkHttp `Call.cancel()` FIRST: the sole
 *    unblocking authority for a decode thread parked in an AVIO read
 *    (nativeClose blocks on that read via HandleRegistry).
 * 2. `FfmpegNativeBridge.close(decoderHandle)` — decoder stops; no more AVIO
 *    callbacks after return.
 * 3. `registry.unregister(streamHandle)`.
 * Window semantics: a read PARKED at cancel
 * time surfaces IOException → bridge sentinel -2 → AVERROR(EIO); a read that
 * BEGINS after close hits the read-after-close guard → -1 → AVERROR_EOF.
 * Both are benign at teardown; they are distinct signals, named honestly.
 *
 * **Session-build integration:**
 * [SessionFactory] receives this source as a lawful [SeekablePcmSource] and does not
 * need to know it is network-backed (`charter.§I.3`).
 *
 * @param networkInputStream The HTTP stream to decode. Caller is responsible for
 *   constructing this via [NetworkInputStream.open] and inspecting the [StreamOpenOutcome].
 * @param registry Application-scoped [StreamHandleRegistry]. Injected — not accessed
 *   via singleton — to enable unit testing without native libraries.
 */
internal class HttpPcmStreamSource(
    private val networkInputStream: NetworkInputStream,
    private val registry: StreamHandleRegistry,
) : SeekablePcmSource, ConcurrentCloseSafe, DecodeEndWitness {

    companion object {
        private const val TAG = "HttpPcmStreamSource"
    }

    private val decoderHandle = AtomicLong(0L)
    private var streamHandle: Long = 0L

    private var _sampleRateHz: Int = 0
    private var _channelCount: Int = 0
    private var _sourceBitDepth: Int = 0
    private var _isExhausted: Boolean = false
    private var _totalFrames: Long = 0L
    private var framesDelivered: Long = 0L

    private var _codecName: String = ""
    private var _containerFormat: String = ""
    private var _durationUs: Long = 0L
    private var _bitrateBps: Int = 0
    private var _replayGain: ReplayGainTags? = null
    private var _sampleEncoding: SampleEncoding? = null
    private var _streamTags: StreamChartaTags? = null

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

    /** Total frame count from FFmpeg container metadata. 0 if unknown. */
    val totalFrames: Long get() = _totalFrames

    /** Codec name reported by FFmpeg (e.g. "flac", "mp3"). */
    val codecName: String get() = _codecName

    /** The codec profile FFmpeg read at open ([FfmpegNativeSourceInfo.profile]); settled at open. */
    val profile: Int get() = _profile
    private var _profile: Int = FfmpegNativeSourceInfo.PROFILE_UNKNOWN

    /** Container format reported by FFmpeg (e.g. "flac", "mov,mp4,m4a,3gp,3g2,mj2"). */
    val containerFormat: String get() = _containerFormat

    /** Duration in microseconds from FFmpeg. 0 if unknown. */
    val durationUs: Long get() = _durationUs

    /** Bitrate in bps from FFmpeg. 0 if unknown. */
    val bitrateBps: Int get() = _bitrateBps

    /**
     * ReplayGain tags extracted via FFmpeg's metadata dict path.
     * Null if no tags were present or codec is Opus (FFmpeg applies Opus output_gain
     * automatically; C++ gate prevents double-application via [ApplyOpusReplayGainGuard]).
     * Settled at [open] time.
     */
    val replayGain: ReplayGainTags? get() = _replayGain

    /**
     * Sample encoding (integer or float) of the live decode, for the Pipeline Peek's Format row.
     * Settled at [open]: [FfmpegNativeBridge.isIntegerEligible] is read once on the open decoder
     * handle, after [FfmpegNativeBridge.getSourceInfo], and classed with the container and codec
     * names by [stateEncoding]. Null when unwitnessed. See [SampleEncoding].
     */
    val sampleEncoding: SampleEncoding? get() = _sampleEncoding

    /**
     * Textual tags decoded from the stream's container metadata.
     * Settled at [open] time from the SAME
     * `avformat_find_stream_info` probe that supplies the format fields above
     * (no additional read). Null when the container carries none of the four
     * surfaced tags; individual fields null when that tag is absent (JNI
     * blank-string sentinels folded here, at the boundary).
     */
    val streamTags: StreamChartaTags? get() = _streamTags

    /**
     * `Content-Type` header observed at HTTP GET time.
     * Delegated to [NetworkInputStream.observedContentType]. Used for
     * transcoding detection via `TranscodingDetector`.
     */
    val observedContentType: String? get() = networkInputStream.observedContentType

    /**
     * Whether the server does not honour HTTP `Range` requests.
     * Delegated to [NetworkInputStream.rangeUnsupported]. Used for
     * `NetworkStreamDescriptor`.
     */
    val rangeUnsupported: Boolean get() = networkInputStream.rangeUnsupported

    /**
     * Open the HTTP stream and initialise the FFmpeg decoder.
     *
     * **Registration sequence:**
     * 1. Register [networkInputStream] in [registry] → obtain [streamHandle].
     * 2. Call [FfmpegNativeBridge.openFromStream] with [streamHandle] → obtain [decoderHandle].
     * 3. Fetch [FfmpegNativeSourceInfo] via [FfmpegNativeBridge.getSourceInfo].
     * 4. Populate stream metadata fields.
     *
     * **Admission rejection:** if channel count > 2, the decoder is closed and the
     * stream handle is unregistered before throwing.
     *
     * @throws IllegalStateException if the FFmpeg library is unavailable, if the stream
     *   cannot be decoded, or if channel count > 2.
     */
    fun open() {
        if (!FfmpegNativeBridge.isAvailable()) {
            throw IllegalStateException(
                "FFmpeg native library not available: ${FfmpegNativeBridge.lastError()}"
            )
        }

        val handle = registry.register(networkInputStream)
        streamHandle = handle

        val dHandle = FfmpegNativeBridge.openFromStream(handle)
        if (dHandle == 0L) {
            registry.unregister(handle)
            streamHandle = 0L
            throw IllegalStateException(
                "FFmpeg stream open failed: ${FfmpegNativeBridge.lastError()}"
            )
        }
        decoderHandle.set(dHandle)

        val info: FfmpegNativeSourceInfo = FfmpegNativeBridge.getSourceInfo(dHandle)
            ?: run {
                FfmpegNativeBridge.close(dHandle)
                decoderHandle.set(0L)
                registry.unregister(handle)
                streamHandle = 0L
                throw IllegalStateException(
                    "FFmpeg stream info missing: ${FfmpegNativeBridge.lastError()}"
                )
            }

        if (info.channels > 2) {
            FfmpegNativeBridge.close(dHandle)
            decoderHandle.set(0L)
            registry.unregister(handle)
            streamHandle = 0L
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
        _bitrateBps = info.bitrateBps

        // Stream tags — blank-string JNI sentinels fold to null HERE, at the
        // boundary, so downstream consumers never see a fabricated empty-string tag.
        // All-absent collapses the whole carrier to null (absence stays absent, charter.§I.1).
        _streamTags = StreamChartaTags(
            title = info.title.takeUnless { it.isBlank() },
            artist = info.artist.takeUnless { it.isBlank() },
            album = info.album.takeUnless { it.isBlank() },
            year = info.year,
        ).takeUnless { it.title == null && it.artist == null && it.album == null && it.year == null }

        // ReplayGain via four-float NaN-sentinel path — identical to FfmpegPcmSource:150
        _replayGain = ReplayGainTagParser.fromNativeFloats(
            trackGain = info.rgTrackGainDb,
            albumGain = info.rgAlbumGainDb,
            trackPeak = info.rgTrackPeakLinear,
            albumPeak = info.rgAlbumPeakLinear,
        )
        // One read on the live, successfully opened decoder handle.
        _sampleEncoding = stateEncoding(
            containerFormat = _containerFormat,
            codecName = _codecName,
            integerEligible = FfmpegNativeBridge.isIntegerEligible(dHandle),
        )

        Log.i(
            TAG,
            "Opened: codec=$_codecName container=$_containerFormat " +
                "rate=$_sampleRateHz ch=$_channelCount bits=$_sourceBitDepth " +
                "frames=$_totalFrames rg=${_replayGain != null} " +
                "contentType=${observedContentType} rangeUnsupported=$rangeUnsupported"
        )
    }

    override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
        if (_isExhausted || decoderHandle.get() == 0L) return 0

        var framesWritten = 0

        // Drain pending leftover from previous native read
        if (pendingFrames > 0) {
            val framesToCopy = minOf(pendingFrames, requestedFrames)
            val samplesToCopy = framesToCopy * _channelCount
            System.arraycopy(pendingBuffer!!, pendingOffset, target, 0, samplesToCopy)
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
            val result = FfmpegNativeBridge.readFrames(decoderHandle.get(), remaining)
                ?: break  // native error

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
                samplesToCopy,
            )
            framesWritten += framesToCopy

            if (framesToCopy < available) {
                pendingBuffer = result.pcmFloatInterleaved
                pendingOffset = samplesToCopy
                pendingFrames = available - framesToCopy
            }

            if (result.endOfStream) {
                if (pendingFrames == 0) markExhausted()
                break
            }
        }

        framesDelivered += framesWritten
        return framesWritten
    }

    /**
     * Seek to [framePosition]. Delegates to [FfmpegNativeBridge.seekToFrame] which calls
     * `av_seek_frame(AVSEEK_FLAG_BACKWARD)` → AVIO seek callback → [NetworkInputStream.seek].
     * Seek is approximate for VBR content; FFmpeg handles frame discard post-seek.
     */
    override fun seekTo(framePosition: Long) {
        val handle = decoderHandle.get()
        if (handle == 0L) return
        val clamped = if (_totalFrames > 0) framePosition.coerceIn(0, _totalFrames) else framePosition.coerceAtLeast(0)
        val success = FfmpegNativeBridge.seekToFrame(handle, clamped)
        if (success) {
            pendingBuffer = null
            pendingOffset = 0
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
            FfmpegNativeBridge.endReason(decoderHandle.get()) == FfmpegNativeBridge.END_REASON_SHAPE_CHANGED
        _isExhausted = true
    }

    /**
     * Close the decoder and release all resources.
     *
     * **Teardown order (transport-cancel FIRST):**
     * 1. `networkInputStream.close()` — OkHttp `Call.cancel()` FIRST. This is
     *    the only mechanism that unblocks a decode thread parked inside an
     *    AVIO read on a stalled socket. Native close first would stall:
     *    `HandleRegistry.Destroy` blocks until the in-flight read
     *    returns, and that read can only be unblocked by the cancel that would be
     *    sequenced AFTER it: a skip against a stalled server would wait out
     *    the full 30s read timeout (× reconnect attempts). Cancel-first makes
     *    the blocked read throw typed `IOException` within OkHttp's cancel
     *    window; the AVIO callback maps it to the error sentinel; the decode
     *    call returns; step 2 then completes promptly.
     * 2. `nativeClose(decoderHandle)` — FFmpeg decoder stops; blocks (briefly,
     *    post-cancel) on any in-flight callback per HandleRegistry discipline;
     *    no more AVIO callbacks after return. Window semantics: a read PARKED
     *    at cancel surfaces IOException → sentinel -2 → AVERROR(EIO); a read
     *    BEGINNING after close hits the read-after-close guard → -1 →
     *    AVERROR_EOF. Both benign at teardown; distinct signals, named honestly.
     * 3. `registry.unregister(streamHandle)` — after nativeClose, so any
     *    truly-late lookup still resolves (and meets the closed stream).
     *
     * Idempotent: multiple calls are safe.
     */
    override fun close() {
        // Step 1: cancel the transport FIRST — the sole unblocking authority
        // for a read parked on a stalled socket (see KDoc ordering rationale).
        networkInputStream.close()

        val dHandle = decoderHandle.getAndSet(0L)
        if (dHandle != 0L) {
            // Step 2: stop native decoder (no more AVIO callbacks after this)
            FfmpegNativeBridge.close(dHandle)
        }

        // Step 3: unregister (late AVIO callbacks now see null and return error sentinel)
        val sHandle = streamHandle
        if (sHandle != 0L) {
            registry.unregister(sHandle)
            streamHandle = 0L
        }

        pendingBuffer = null
        pendingOffset = 0
        pendingFrames = 0
    }
}
