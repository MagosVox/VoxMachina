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
import com.voxmachinaaudio.player.audio.decode.FlacNativeBridge
import com.voxmachinaaudio.player.audio.decode.FlacNativeSourceInfo
import com.voxmachinaaudio.player.audio.source.SeekablePcmByteSource
import com.voxmachinaaudio.player.network.stream.NetworkInputStream
import com.voxmachinaaudio.player.network.stream.StreamHandleRegistry
import java.util.concurrent.atomic.AtomicLong

/**
 * Integer bypass [SeekablePcmByteSource] backed by a [NetworkInputStream] decoded
 * via the native libFLAC stream bridge.
 *
 * The integer-lane sibling of
 * [HttpFlacStreamSource] (float). Mirrors [HttpIntegerStreamSource] structurally
 * (registration/teardown/drain-pattern), substituting [FlacNativeBridge] for
 * [com.voxmachinaaudio.player.audio.decode.FfmpegNativeBridge]. Parallel to
 * [com.voxmachinaaudio.player.audio.decode.FlacIntegerPcmSource] (FD-backed) on
 * the local lane.
 *
 * **No `isIntegerEligible` gate (divergence from [HttpIntegerStreamSource]'s
 * template — deliberate).** [HttpIntegerStreamSource] queries
 * `FfmpegNativeBridge.isIntegerEligible` because ffmpeg also decodes float-native
 * codecs (MP3, AAC, Vorbis, Opus) through the SAME bridge and must reject those for
 * the integer path. libFLAC decodes exactly one format — FLAC is inherently
 * integer-lossless (source samples are integer PCM at the container's own bit
 * depth; there is no float-native FLAC variant) — so no analogous eligibility
 * question exists here. Bit-depth provability (validated in [open]) is the sole admission
 * gate, exactly as in [HttpIntegerStreamSource].
 *
 * **Architecture:**
 * On [open], the [NetworkInputStream] is registered in [StreamHandleRegistry] to obtain
 * a numeric handle. The handle is passed to [FlacNativeBridge.openFromStream], which
 * calls `FLAC__stream_decoder_init_stream` with five callbacks (read/seek/tell/length/eof)
 * that bounce back into Kotlin via
 * [com.voxmachinaaudio.player.network.stream.StreamHandleBridge]. Native never
 * holds a JNI global ref to the [NetworkInputStream]; native holds only the numeric handle.
 *
 * **Codec-name normalization.** Mirrors [HttpFlacStreamSource]'s identical rationale:
 * [FlacNativeSourceInfo.codecName] reports `"FLAC/libFLAC"` (the native display string),
 * not the lowercase `"flac"` [com.voxmachinaaudio.player.audio.source.network.TranscodingDetector.EXPECTED_CODECS_BY_MIME]
 * expects. [codecName] is hardcoded `"flac"` at [open] time — the same string ffmpeg's own
 * `HttpIntegerStreamSource.codecName` reports for an ffmpeg-decoded FLAC stream — so the
 * decode-truth comparator behaves identically regardless of which decoder produced the bytes.
 *
 * **Byte-identical contract:**
 * [FlacNativeBridge.readFramesInteger] produces byte-identical PCM frames for a given
 * source regardless of whether the source was opened via FD ([FlacNativeBridge.openFromFd],
 * [com.voxmachinaaudio.player.audio.decode.FlacIntegerPcmSource]) or stream (this class).
 * The stream path reaches the SAME native `ReadFramesInteger`/`WriteCallback` internals as
 * the FD path — only the init differs.
 *
 * **Teardown contract (mirrored from [HttpIntegerStreamSource] / [HttpFlacStreamSource]):**
 * [close] always executes in this order:
 * 1. `networkInputStream.close()` — OkHttp `Call.cancel()` FIRST: the sole
 *    mechanism that unblocks a decode thread parked in a libFLAC read callback
 *    on a stalled socket (native `Close` blocks on that read via `StreamHandleRegistry`).
 * 2. `FlacNativeBridge.close(decoderHandle)` — native decoder stops; no more
 *    stream callbacks after return.
 * 3. `registry.unregister(streamHandle)`.
 * 4. Clear pending byte buffer.
 *
 * @param networkInputStream The HTTP stream to decode. Caller is responsible for
 *   constructing this via [NetworkInputStream.open] and inspecting the [StreamOpenOutcome].
 * @param registry Application-scoped [StreamHandleRegistry]. Injected — not accessed
 *   via singleton — to enable unit testing without native libraries.
 */
internal class HttpFlacIntegerStreamSource(
    private val networkInputStream: NetworkInputStream,
    private val registry: StreamHandleRegistry,
) : SeekablePcmByteSource {

    companion object {
        private const val TAG = "HttpFlacIntegerStreamSource"
    }

    private val decoderHandle = AtomicLong(0L)
    private var streamHandle: Long = 0L

    private var _sampleRateHz: Int = 0
    private var _channelCount: Int = 0
    private var _bitDepth: Int = 0
    private var _bytesPerSample: Int = 0
    private var _isExhausted: Boolean = false
    private var _totalFrames: Long = 0L
    // Hardcoded "flac" at open() — NOT the raw native "FLAC/libFLAC" display
    // string. See class KDoc "Codec-name normalization".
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

    /** Total frame count from libFLAC's STREAMINFO. 0 if unknown. */
    val totalFrames: Long get() = _totalFrames

    /**
     * Codec name for decode-truth comparison — always `"flac"` once [open]
     * has succeeded (empty string before). See class KDoc "Codec-name
     * normalization" for why this is NOT the raw native display string.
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
     * Open the HTTP stream and initialise the native libFLAC integer-bypass decoder.
     *
     * **Registration sequence (mirrors [HttpIntegerStreamSource.open]):**
     * 1. Register [networkInputStream] in [registry] → obtain [streamHandle].
     * 2. Call [FlacNativeBridge.openFromStream] with [streamHandle] → obtain [decoderHandle].
     * 3. Fetch [FlacNativeSourceInfo] via [FlacNativeBridge.getSourceInfo].
     * 4. Validate channel count (stereo-only admission).
     * 5. Validate bit depth (> 0 required — BIT_PERFECT requires provable bit depth).
     * 6. Populate stream metadata fields, hardcoding [codecName] to `"flac"`.
     *
     * Every failure path closes [networkInputStream] before throwing — no leaked
     * OkHttp `Call` / TCP socket on any exit (mirrors [HttpIntegerStreamSource]).
     *
     * @throws IllegalStateException if the native libFLAC library is unavailable, if the
     *   stream cannot be decoded, if channel count > 2, or if bit depth is unknown.
     */
    fun open() {
        if (!FlacNativeBridge.isAvailable()) {
            // Close the stream immediately — registration has not yet occurred but the
            // NetworkInputStream was opened by the caller and must be released on every
            // failure path to avoid leaking the OkHttp Call + TCP socket.
            networkInputStream.close()
            throw IllegalStateException(
                "FlacNativeBridge native library not available: ${FlacNativeBridge.lastError()}"
            )
        }

        val handle = registry.register(networkInputStream)
        streamHandle = handle

        val dHandle = FlacNativeBridge.openFromStream(handle)
        if (dHandle == 0L) {
            registry.unregister(handle)
            streamHandle = 0L
            networkInputStream.close()
            throw IllegalStateException(
                "FLAC stream open failed: ${FlacNativeBridge.lastError()}"
            )
        }
        decoderHandle.set(dHandle)

        val info: FlacNativeSourceInfo = FlacNativeBridge.getSourceInfo(dHandle)
            ?: run {
                FlacNativeBridge.close(dHandle)
                decoderHandle.set(0L)
                registry.unregister(handle)
                streamHandle = 0L
                networkInputStream.close()
                throw IllegalStateException(
                    "FLAC stream info missing: ${FlacNativeBridge.lastError()}"
                )
            }

        // Step 4: admission rejection — stereo-only (mirrors HttpIntegerStreamSource)
        if (info.channels > 2) {
            FlacNativeBridge.close(dHandle)
            decoderHandle.set(0L)
            registry.unregister(handle)
            streamHandle = 0L
            networkInputStream.close()
            throw IllegalStateException(
                "Unsupported: ${info.channels} channels (stereo only)"
            )
        }

        // Step 5: bit depth validation — BIT_PERFECT requires provable bit depth
        // (mirrors HttpIntegerStreamSource / FlacIntegerPcmSource). Unknown bit
        // depth (0) is a hard rejection — no "?: 16" best-guess default.
        val bitDepthRaw = info.bitDepth
        if (bitDepthRaw <= 0) {
            FlacNativeBridge.close(dHandle)
            decoderHandle.set(0L)
            registry.unregister(handle)
            streamHandle = 0L
            networkInputStream.close()
            throw IllegalStateException(
                "Cannot prove bit-perfect: bit depth unknown for FLAC stream"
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
        _totalFrames = info.totalSamples
        // Hardcoded, NOT info.codecName — see class KDoc "Codec-name normalization".
        _codecName = "flac"

        Log.i(
            TAG,
            "Opened: codec=$_codecName container=${info.containerFormat} " +
                "rate=$_sampleRateHz ch=$_channelCount bits=$_bitDepth bps=$_bytesPerSample " +
                "frames=$_totalFrames contentType=${observedContentType} rangeUnsupported=$rangeUnsupported"
        )
    }

    override fun readBytes(target: ByteArray, requestedFrames: Int): Int {
        if (_isExhausted || decoderHandle.get() == 0L) return 0

        val bpf = _channelCount * _bytesPerSample
        var framesWritten = 0

        // Drain any pending leftover from a previous native read that returned more frames
        // than requested (mirrors HttpIntegerStreamSource.readBytes / FlacIntegerPcmSource).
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
            val result = FlacNativeBridge.readFramesInteger(decoderHandle.get(), remaining)
            if (result == null) {
                // Native decode error with no result at all — degrade to clean EOS
                // rather than returning 0 frames with the exhausted latch unset
                // (mirrors FlacIntegerPcmSource — avoids a starvation-read poll forever).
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
                if (pendingFrames == 0) _isExhausted = true
                break
            }
        }

        return framesWritten
    }

    /**
     * Seek to [framePosition]. Converts frames to microseconds and delegates to
     * [FlacNativeBridge.seekToUs] — mirrors [HttpFlacStreamSource.seekTo] (the
     * float sibling). [FlacNativeBridge] exposes no frame-indexed seek entry
     * point (unlike ffmpeg's `seekToFrame`); microseconds is libFLAC's native
     * seek unit on both the FD and stream paths.
     *
     * **BD-I3 (§4 / §6 residual):** libFLAC's `seek_absolute` hard-requires
     * `LENGTH_STATUS_OK` — a no-`Content-Length` server was already excluded from
     * routing at the seekability pre-gate ([com.voxmachinaaudio.player.engine.workflow.shouldRouteNetworkStreamToFlac]),
     * so any [HttpFlacIntegerStreamSource] reaching this call always has a known
     * [NetworkInputStream.contentLength].
     */
    override fun seekTo(framePosition: Long) {
        val handle = decoderHandle.get()
        if (handle == 0L) return
        val positionUs = if (_sampleRateHz > 0) {
            framePosition * 1_000_000L / _sampleRateHz
        } else 0L
        val success = FlacNativeBridge.seekToUs(handle, positionUs)
        // Clear pending leftover and the exhausted latch on BOTH outcomes — mirrors
        // FlacIntegerPcmSource.seekTo's rationale: on failure the native side has
        // flushed the decoder to SEARCH_FOR_FRAME_SYNC, a known-good state for the
        // next read.
        pendingBuffer = null
        pendingOffsetBytes = 0
        pendingFrames = 0
        _isExhausted = false
        if (success) {
            Log.i(TAG, "Seek to frame $framePosition (${positionUs}us) — success")
        } else {
            Log.w(TAG, "Seek to frame $framePosition failed: ${FlacNativeBridge.lastError()}")
        }
    }

    /**
     * Close the decoder and release all resources.
     *
     * **Teardown order (I14 — see class KDoc "Teardown contract").
     * Idempotent: multiple calls are safe.
     */
    override fun close() {
        // Step 1: cancel the transport FIRST — the sole unblocking authority
        // for a decode thread parked in a libFLAC read callback on a stalled socket.
        networkInputStream.close()

        val dHandle = decoderHandle.getAndSet(0L)
        if (dHandle != 0L) {
            // Step 2: stop native decoder (no more stream callbacks after this)
            FlacNativeBridge.close(dHandle)
        }

        // Step 3: unregister (late callbacks now see null and return error sentinel)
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
