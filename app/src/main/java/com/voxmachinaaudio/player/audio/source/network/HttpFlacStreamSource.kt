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
import com.voxmachinaaudio.player.audio.diagnostics.ReplayGainTagParser
import com.voxmachinaaudio.player.audio.diagnostics.ReplayGainTags
import com.voxmachinaaudio.player.audio.diagnostics.StreamChartaTags
import com.voxmachinaaudio.player.audio.source.ConcurrentCloseSafe
import com.voxmachinaaudio.player.audio.source.SeekablePcmSource
import com.voxmachinaaudio.player.network.stream.NetworkInputStream
import com.voxmachinaaudio.player.network.stream.StreamHandleRegistry
import java.util.concurrent.atomic.AtomicLong

/**
 * [SeekablePcmSource] backed by a [NetworkInputStream] decoded via the native
 * libFLAC stream bridge.
 *
 * The network-side mirror of
 * [FlacPcmSource][com.voxmachinaaudio.player.audio.decode.FlacPcmSource]
 * (FD-backed) built structurally atop [HttpPcmStreamSource]'s own proven
 * network-registration/teardown shape (call [FlacNativeBridge.openFromStream]).
 *
 * **Architecture:**
 * On [open], the [NetworkInputStream] is registered in [StreamHandleRegistry] to obtain
 * a numeric handle. The handle is passed to [FlacNativeBridge.openFromStream], which
 * calls `FLAC__stream_decoder_init_stream` with five callbacks (read/seek/tell/length/eof)
 * that bounce back into Kotlin via
 * [com.voxmachinaaudio.player.network.stream.StreamHandleBridge]. Native never
 * holds a JNI global ref to the [NetworkInputStream]; native holds only the numeric handle.
 *
 * **Float-only.** This source implements
 * [SeekablePcmSource] (float PCM) only. The engine's integer bypass for HTTP(S)
 * sources is wired at a structurally SEPARATE seam
 * ([com.voxmachinaaudio.player.engine.session.SessionCreationDispatcher.tryBuildIntegerSession]'s
 * `isHttpUri` branch): it opens its OWN independent [NetworkInputStream] and
 * ALWAYS builds [HttpIntegerStreamSource] (ffmpeg AVIO) for any `http(s)://`
 * request, keyed purely on URI scheme — never on
 * [com.voxmachinaaudio.player.audio.diagnostics.SourceMetadata.decoderPath]
 * (that field only gates the LOCAL-URI integer-source `when`, unreached for any
 * network request). A libFLAC integer-bypass network sibling would therefore be
 * dead code today — no call site would construct it. Network-FLAC integer bypass would
 * require threading a decoder-choice signal into `tryBuildIntegerSession`'s
 * `isHttpUri` arm, not merely building the source class.
 *
 * **Codec-name normalization.** The native bridge's
 * [FlacNativeSourceInfo.codecName] reports the display string `"FLAC/libFLAC"`
 * (`flac_decoder_wrapper.cpp`), NOT the lowercase `"flac"` that
 * [TranscodingDetector.EXPECTED_CODECS_BY_MIME]'s `"audio/flac"` row expects
 * (exact-match comparator, no wildcard). Passing the raw native string through
 * [TranscodingDetector.decodedCodecContradictsAdvertised] would manufacture a
 * FALSE contradiction on every legitimately-decoded network FLAC stream. This
 * class therefore does NOT surface the raw native string as [codecName] —
 * [codecName] is hardcoded `"flac"` at [open] time, matching FFmpeg's own
 * lowercase convention (the SAME string [HttpPcmStreamSource.codecName] reports
 * for an ffmpeg-decoded FLAC stream) so the resolver's decode-truth comparator
 * behaves identically regardless of which decoder produced the bytes. The
 * native display string is not otherwise needed — [containerFormat] carries the
 * native container label unchanged for diagnostic logging.
 *
 * **Metadata extraction:**
 * All format, ReplayGain, and tag metadata is extracted by libFLAC's
 * `process_until_end_of_metadata` path (identical to the local-file [openFromFd][FlacNativeBridge.openFromFd]
 * path) via [FlacNativeBridge.getSourceInfo].
 *
 * **Teardown contract (mirrors [HttpPcmStreamSource] exactly, same
 * blocked-read rationale: [StreamHandleBridge][com.voxmachinaaudio.player.network.stream.StreamHandleBridge]
 * is the shared callback-dispatch seam for both native decoders):**
 * [close] always executes in this order:
 * 1. `networkInputStream.close()` — OkHttp `Call.cancel()` FIRST: the sole
 *    unblocking authority for a decode thread parked in a libFLAC read
 *    callback (native `Close`/`nativeClose` blocks on that read via
 *    `StreamHandleRegistry`).
 * 2. `FlacNativeBridge.close(decoderHandle)` — decoder stops; no more stream
 *    callbacks after return.
 * 3. `registry.unregister(streamHandle)`.
 *
 * **Session-build integration:**
 * [SessionFactory] receives this source as a lawful [SeekablePcmSource] and does not
 * need to know it is network-backed or which native decoder produced it (charter.§I.3).
 *
 * @param networkInputStream The HTTP stream to decode. Caller is responsible for
 *   constructing this via [NetworkInputStream.open] and inspecting the [StreamOpenOutcome].
 * @param registry Application-scoped [StreamHandleRegistry]. Injected — not accessed
 *   via singleton — to enable unit testing without native libraries.
 */
internal class HttpFlacStreamSource(
    private val networkInputStream: NetworkInputStream,
    private val registry: StreamHandleRegistry,
) : SeekablePcmSource, ConcurrentCloseSafe {

    companion object {
        private const val TAG = "HttpFlacStreamSource"
    }

    private val decoderHandle = AtomicLong(0L)
    private var streamHandle: Long = 0L

    private var _sampleRateHz: Int = 0
    private var _channelCount: Int = 0
    private var _sourceBitDepth: Int = 0
    private var _isExhausted: Boolean = false
    private var _totalFrames: Long = 0L
    private var framesDelivered: Long = 0L

    // Hardcoded "flac" at open() — NOT the raw native "FLAC/libFLAC" display
    // string. See class KDoc "Codec-name normalization".
    private var _codecName: String = ""
    private var _containerFormat: String = ""
    private var _replayGain: ReplayGainTags? = null
    private var _streamTags: StreamChartaTags? = null

    // Leftover buffer from native reads that exceeded the requested frame count
    private var pendingBuffer: FloatArray? = null
    private var pendingOffset: Int = 0
    private var pendingFrames: Int = 0

    override val sampleRateHz: Int get() = _sampleRateHz
    override val channelCount: Int get() = _channelCount
    override val sourceBitDepth: Int get() = _sourceBitDepth
    override val isExhausted: Boolean get() = _isExhausted

    /** Total frame count from libFLAC's STREAMINFO. 0 if unknown. */
    val totalFrames: Long get() = _totalFrames

    /**
     * Codec name for decode-truth comparison — always `"flac"` once [open]
     * has succeeded (empty string before). See class KDoc "Codec-name
     * normalization" for why this is NOT the raw native display string.
     */
    val codecName: String get() = _codecName

    /** Container format reported by libFLAC (e.g. "FLAC"). */
    val containerFormat: String get() = _containerFormat

    /**
     * ReplayGain tags extracted via libFLAC's Vorbis-comment path.
     * Null if no tags were present. Settled at [open] time.
     */
    val replayGain: ReplayGainTags? get() = _replayGain

    /**
     * Textual tags decoded from the stream's Vorbis comment block — mirrors
     * [HttpPcmStreamSource.streamTags]. Settled at [open] time from the SAME
     * `process_until_end_of_metadata` probe that supplies the format fields
     * above (no additional read). Null when the stream carries none of the
     * four surfaced tags.
     */
    val streamTags: StreamChartaTags? get() = _streamTags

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
     * Open the HTTP stream and initialise the native libFLAC stream decoder.
     *
     * **Registration sequence:**
     * 1. Register [networkInputStream] in [registry] → obtain [streamHandle].
     * 2. Call [FlacNativeBridge.openFromStream] with [streamHandle] → obtain [decoderHandle].
     * 3. Fetch [FlacNativeSourceInfo] via [FlacNativeBridge.getSourceInfo].
     * 4. Admission rejection: if channel count > 2, close the decoder and unregister
     *    the stream handle before throwing (mirrors [HttpPcmStreamSource]'s stereo-only gate).
     * 5. Populate stream metadata fields, hardcoding [codecName] to `"flac"`.
     *
     * @throws IllegalStateException if the native libFLAC library is unavailable, if the
     *   stream cannot be decoded, or if channel count > 2.
     */
    fun open() {
        if (!FlacNativeBridge.isAvailable()) {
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
                throw IllegalStateException(
                    "FLAC stream info missing: ${FlacNativeBridge.lastError()}"
                )
            }

        // Step 4: admission rejection — stereo-only (mirrors HttpPcmStreamSource)
        if (info.channels > 2) {
            FlacNativeBridge.close(dHandle)
            decoderHandle.set(0L)
            registry.unregister(handle)
            streamHandle = 0L
            throw IllegalStateException(
                "Unsupported: ${info.channels} channels (stereo only)"
            )
        }

        _sampleRateHz = info.sampleRate
        _channelCount = info.channels
        // 0-sentinel convention (matches HttpPcmStreamSource / the network
        // decode-truth witnesses' own "0 = unreported" contract) — NOT the
        // local FD path's "?: 16" best-guess default. See TranscodingDetector.
        _sourceBitDepth = info.bitDepth.takeIf { it > 0 } ?: 0
        _totalFrames = info.totalSamples
        // Hardcoded, NOT info.codecName — see class KDoc "Codec-name normalization".
        _codecName = "flac"
        _containerFormat = info.containerFormat

        // Stream tags — blank-string JNI sentinels fold to null HERE, at the
        // boundary, mirroring HttpPcmStreamSource's identical fold: absence stays
        // absent (charter.§I.1), never a fabricated empty-string tag.
        _streamTags = StreamChartaTags(
            title = info.title.takeUnless { it.isBlank() },
            artist = info.artist.takeUnless { it.isBlank() },
            album = info.album.takeUnless { it.isBlank() },
            year = info.year,
        ).takeUnless { it.title == null && it.artist == null && it.album == null && it.year == null }

        _replayGain = ReplayGainTagParser.fromNativeFloats(
            trackGain = info.rgTrackGainDb,
            albumGain = info.rgAlbumGainDb,
            trackPeak = info.rgTrackPeakLinear,
            albumPeak = info.rgAlbumPeakLinear,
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
            val result = FlacNativeBridge.readFrames(decoderHandle.get(), remaining)
            if (result == null) {
                // Native decode error with no result at all — degrade to clean EOS
                // rather than returning 0 frames with the exhausted latch unset
                // (mirrors FlacPcmSource — avoids a starvation-read poll forever).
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
                samplesToCopy,
            )
            framesWritten += framesToCopy

            if (framesToCopy < available) {
                pendingBuffer = result.pcmFloatInterleaved
                pendingOffset = samplesToCopy
                pendingFrames = available - framesToCopy
            }

            if (result.endOfStream) {
                if (pendingFrames == 0) _isExhausted = true
                break
            }
        }

        framesDelivered += framesWritten
        return framesWritten
    }

    /**
     * Seek to [framePosition]. Converts frames to microseconds and delegates to
     * [FlacNativeBridge.seekToUs], which calls `FLAC__stream_decoder_seek_absolute`
     * → the seek/tell/length callbacks → [NetworkInputStream.seek]/[NetworkInputStream.currentPosition]/
     * [NetworkInputStream.contentLength].
     *
     * libFLAC's `seek_absolute` hard-requires
     * `LENGTH_STATUS_OK` — a no-`Content-Length` server was already excluded from
     * routing at the resolver's seekability pre-gate, so any [HttpFlacStreamSource]
     * reaching this call always has a known [NetworkInputStream.contentLength].
     */
    override fun seekTo(framePosition: Long) {
        val handle = decoderHandle.get()
        if (handle == 0L) return
        val positionUs = if (_sampleRateHz > 0) {
            framePosition * 1_000_000L / _sampleRateHz
        } else 0L
        val success = FlacNativeBridge.seekToUs(handle, positionUs)
        // Clear pending leftover and the exhausted latch on BOTH outcomes — mirrors
        // FlacPcmSource.seekTo's rationale: on failure the native side has flushed
        // the decoder to SEARCH_FOR_FRAME_SYNC, a known-good state for the next read.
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

    /**
     * Close the decoder and release all resources.
     *
     * **Teardown order (I14 — see class KDoc "Teardown contract"). Idempotent:
     * multiple calls are safe.
     */
    override fun close() {
        // Step 1: cancel the transport FIRST — the sole unblocking authority
        // for a read parked on a stalled socket (see class KDoc ordering rationale).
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
        pendingOffset = 0
        pendingFrames = 0
    }
}
