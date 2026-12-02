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
import com.voxmachinaaudio.player.audio.source.SeekablePcmByteSource
import com.voxmachinaaudio.player.network.stream.NetworkInputStream
import com.voxmachinaaudio.player.network.stream.StreamHandleRegistry
import com.voxmachinaaudio.player.common.DecodeEndWitness
import java.util.concurrent.atomic.AtomicLong

/**
 * Integer bypass [SeekablePcmByteSource] backed by a [NetworkInputStream] decoded
 * via the FFmpeg AVIO bridge.
 *
 * **Architecture:**
 * On [open], the [NetworkInputStream] is registered in [StreamHandleRegistry] to obtain
 * a numeric handle. The handle is passed to [FfmpegNativeBridge.openFromStream], which
 * allocates an FFmpeg AVIO context whose read/seek callbacks bounce back into Kotlin via
 * [com.voxmachinaaudio.player.network.stream.StreamHandleBridge]. After a successful
 * open, [FfmpegNativeBridge.isIntegerEligible] is queried. If the codec is not integer-eligible
 * (float-native codecs such as MP3, AAC, Vorbis, Opus), the decoder is closed and the stream
 * is cleaned up before throwing [IllegalStateException] — the caller is expected to catch
 * this and fall back to [HttpPcmStreamSource].
 *
 * No platform-coupling Android imports per `charter.§I.6` (Context, Uri, UsbManager etc.).
 * `android.util.Log` is acceptable per established sibling pattern ([HttpPcmStreamSource]).
 * Sibling of [HttpPcmStreamSource] (float) for the integer bypass pipeline. Parallel to
 * [com.voxmachinaaudio.player.audio.decode.FfmpegIntegerPcmSource] (FD-backed).
 *
 * **Teardown contract (mirrored from [HttpPcmStreamSource]; transport-cancel FIRST):**
 * [close] always executes in this order:
 * 1. `networkInputStream.close()` — OkHttp `Call.cancel()` FIRST: the sole
 *    mechanism that unblocks a decode thread parked in an AVIO read on a
 *    stalled socket (nativeClose blocks on that read via HandleRegistry).
 * 2. `FfmpegNativeBridge.close(decoderHandle)` — native decoder stops; no more
 *    AVIO callbacks after return (a read parked at cancel → IOException → -2 →
 *    AVERROR(EIO); a read beginning after close → -1 → AVERROR_EOF).
 * 3. `registry.unregister(streamHandle)`.
 * 4. Clear pending byte buffer.
 *
 * **Byte-identical contract:**
 * `nativeReadFramesInteger` produces byte-identical PCM frames for a given codec/source
 * regardless of whether the source was opened via FD or AVIO stream. The AVIO path reaches
 * the same FFmpeg decode path as the FD path.
 *
 * @param networkInputStream The HTTP stream to decode. Caller is responsible for
 *   constructing this via [NetworkInputStream.open] and inspecting the [StreamOpenOutcome].
 * @param registry Application-scoped [StreamHandleRegistry]. Injected — not accessed
 *   via singleton — to enable unit testing without native libraries.
 */
internal class HttpIntegerStreamSource(
    private val networkInputStream: NetworkInputStream,
    private val registry: StreamHandleRegistry,
) : SeekablePcmByteSource, DecodeEndWitness {

    companion object {
        private const val TAG = "HttpIntegerStreamSource"
    }

    private val decoderHandle = AtomicLong(0L)
    private var streamHandle: Long = 0L

    private var _sampleRateHz: Int = 0
    private var _channelCount: Int = 0
    private var _bitDepth: Int = 0
    private var _bytesPerSample: Int = 0
    private var _isExhausted: Boolean = false
    private var _totalFrames: Long = 0L
    // Decoded codec name, exposed for the decode-truth self-witness at this render site's call sites
    // (SessionCreationDispatcher / QueueEventBridge). Mirrors HttpPcmStreamSource.codecName's identical role at the
    // resolver's Step 6-bis.
    private var _codecName: String = ""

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

    /** Total frame count from FFmpeg container metadata. 0 if unknown. */
    val totalFrames: Long get() = _totalFrames

    /**
     * FFmpeg-reported decoded codec name (e.g. `"flac"`, `"alac"`, `"pcm_s16le"`).
     *
     * Decode-truth self-witness. Exposed so
     * callers can compare against the advertised MIME's expected codec family via
     * [com.voxmachinaaudio.player.audio.source.network.TranscodingDetector.decodedCodecContradictsAdvertised],
     * the same comparator [com.voxmachinaaudio.player.engine.workflow.AndroidPlaybackSourceResolver]'s
     * Step 6-bis uses. Empty string before [open] completes.
     */
    val codecName: String get() = _codecName

    /**
     * `Content-Type` header observed at HTTP GET time.
     * Delegated to [NetworkInputStream.observedContentType].
     */
    val observedContentType: String? get() = networkInputStream.observedContentType

    /**
     * Whether the server does not honour HTTP `Range` requests.
     * Delegated to [NetworkInputStream.rangeUnsupported].
     */
    val rangeUnsupported: Boolean get() = networkInputStream.rangeUnsupported

    /**
     * Open the HTTP stream and initialise the FFmpeg integer-bypass decoder.
     *
     * **Registration sequence:**
     * 1. Register [networkInputStream] in [registry] → obtain [streamHandle].
     * 2. Call [FfmpegNativeBridge.openFromStream] with [streamHandle] → obtain [decoderHandle].
     * 3. Query [FfmpegNativeBridge.isIntegerEligible] — if false, close decoder + unregister
     *    + close stream + throw [IllegalStateException].
     * 4. Fetch [com.voxmachinaaudio.player.audio.decode.FfmpegNativeSourceInfo] via
     *    [FfmpegNativeBridge.getSourceInfo].
     * 5. Validate channel count (stereo-only admission).
     * 6. Validate bit depth (> 0 required — BIT_PERFECT requires provable bit depth).
     * 7. Populate stream metadata fields.
     *
     * @throws IllegalStateException if the FFmpeg library is unavailable, if the stream
     *   cannot be decoded, if the codec is not integer-eligible, if channel count > 2,
     *   or if bit depth is unknown.
     */
    fun open() {
        if (!FfmpegNativeBridge.isAvailable()) {
            // Close the stream immediately — registration has not yet occurred but the
            // NetworkInputStream was opened by the caller and must be released on every
            // failure path to avoid leaking the OkHttp Call + TCP socket.
            networkInputStream.close()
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
            networkInputStream.close()
            throw IllegalStateException(
                "FFmpeg stream open failed: ${FfmpegNativeBridge.lastError()}"
            )
        }
        decoderHandle.set(dHandle)

        // Step 3: integer eligibility gate — float-native codecs (MP3, AAC, Vorbis, Opus)
        // decode to float internally and cannot produce byte-identical integer output.
        // Close decoder + unregister + close stream; caller falls back to HttpPcmStreamSource.
        if (!FfmpegNativeBridge.isIntegerEligible(dHandle)) {
            // Fetch codec name for diagnostic message before closing the handle.
            val codecName = FfmpegNativeBridge.getSourceInfo(dHandle)?.codecName ?: "unknown"
            FfmpegNativeBridge.close(dHandle)
            decoderHandle.set(0L)
            registry.unregister(handle)
            streamHandle = 0L
            networkInputStream.close()
            throw IllegalStateException(
                "Source is not integer-eligible (codec=$codecName)"
            )
        }

        val info = FfmpegNativeBridge.getSourceInfo(dHandle)
            ?: run {
                FfmpegNativeBridge.close(dHandle)
                decoderHandle.set(0L)
                registry.unregister(handle)
                streamHandle = 0L
                networkInputStream.close()
                throw IllegalStateException(
                    "FFmpeg stream info missing: ${FfmpegNativeBridge.lastError()}"
                )
            }

        if (info.channels > 2) {
            FfmpegNativeBridge.close(dHandle)
            decoderHandle.set(0L)
            registry.unregister(handle)
            streamHandle = 0L
            networkInputStream.close()
            throw IllegalStateException(
                "Unsupported: ${info.channels} channels (stereo only)"
            )
        }

        // Step 6: bit depth validation — BIT_PERFECT requires provable bit depth
        // (mirrors FfmpegIntegerPcmSource:133-139). Unknown bit depth (0) is a hard rejection.
        val bitDepthRaw = info.bitDepth
        if (bitDepthRaw <= 0) {
            FfmpegNativeBridge.close(dHandle)
            decoderHandle.set(0L)
            registry.unregister(handle)
            streamHandle = 0L
            networkInputStream.close()
            throw IllegalStateException(
                "Cannot prove bit-perfect: bit depth unknown for codec ${info.codecName}"
            )
        }

        _sampleRateHz = info.sampleRate
        _channelCount = info.channels
        _bitDepth = bitDepthRaw
        _bytesPerSample = when {
            bitDepthRaw <= 8 -> 1
            bitDepthRaw <= 16 -> 2
            bitDepthRaw <= 24 -> 3
            else -> 4
        }
        _totalFrames = info.totalFrames
        _codecName = info.codecName

        Log.i(
            TAG,
            "Opened: codec=${info.codecName} container=${info.containerFormat} " +
                "rate=$_sampleRateHz ch=$_channelCount bits=$_bitDepth bps=$_bytesPerSample " +
                "frames=$_totalFrames contentType=${observedContentType} rangeUnsupported=$rangeUnsupported"
        )
    }

    override fun readBytes(target: ByteArray, requestedFrames: Int): Int {
        if (_isExhausted || decoderHandle.get() == 0L) return 0

        val bpf = _channelCount * _bytesPerSample
        var framesWritten = 0

        // Drain any pending leftover from a previous native read that returned more frames
        // than requested (mirrors FfmpegIntegerPcmSource.readBytes:164-176).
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
            val result = FfmpegNativeBridge.readFramesInteger(decoderHandle.get(), remaining)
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
                if (pendingFrames == 0) markExhausted()
                break
            }
        }

        return framesWritten
    }

    /**
     * Seek to [framePosition]. Delegates to [FfmpegNativeBridge.seekToFrame] which calls
     * `av_seek_frame(AVSEEK_FLAG_BACKWARD)` → AVIO seek callback → [NetworkInputStream.seek].
     * Seek is approximate for VBR content; FFmpeg handles frame discard post-seek.
     *
     * Mirrors [HttpPcmStreamSource.seekTo].
     */
    override fun seekTo(framePosition: Long) {
        val handle = decoderHandle.get()
        if (handle == 0L) return
        val clamped = if (_totalFrames > 0) framePosition.coerceIn(0, _totalFrames) else framePosition.coerceAtLeast(0)
        val success = FfmpegNativeBridge.seekToFrame(handle, clamped)
        if (success) {
            pendingBuffer = null
            pendingOffsetBytes = 0
            pendingFrames = 0
            _isExhausted = false
            _endedAtShapeChange = false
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
     * **Teardown order (mirrored from [HttpPcmStreamSource]; see that
     * class's KDoc for the full
     * rationale): transport-cancel FIRST, then native close, then unregister.**
     *
     * Idempotent: multiple calls are safe.
     */
    override fun close() {
        // Step 1: cancel the transport FIRST — the sole unblocking authority
        // for a decode thread parked in an AVIO read on a stalled socket.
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
        pendingOffsetBytes = 0
        pendingFrames = 0
    }
}
