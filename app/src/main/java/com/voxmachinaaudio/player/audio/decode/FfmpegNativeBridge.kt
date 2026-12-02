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

import android.util.Log

/**
 * JNI bridge to the native FFmpeg software decoder.
 *
 * Library: voxmachina_ffmpeg (separate shared library, LGPL dynamic linking).
 *
 * Rule: FFmpeg is decode-only. Produces interleaved float32 PCM
 * via swresample (format conversion only — no rate change, no remix,
 * no gain, no dither, no amplitude normalization).
 *
 * FD ownership: native owns the FD after `nativeOpenFromFd` enters C++.
 * close() calls ::close(fd). Kotlin must NOT touch the FD after passing it.
 * Bridge-side reclaim: on the pre-entry VM-throwable path (e.g.
 * `UnsatisfiedLinkError` before `nativeOpenFromFd` executes), native did NOT
 * take ownership; the bridge reclaims the detached FD via the `safeNative`
 * `onError` hook at the `openFromFd` site.
 *
 * Stream ownership:
 * [openFromStream] takes a Kotlin-owned handle into [StreamHandleRegistry].
 * Native does NOT own the stream; native holds only the numeric handle.
 * [close] on the Kotlin side removes the handle from the registry AFTER the
 * native decoder handle is closed via [close] (`nativeClose(decoderHandle)`).
 * The teardown order (I14) is:
 * `networkInputStream.close()` (transport-cancel FIRST — the sole unblocking
 * authority for a decode thread parked in an AVIO read; nativeClose blocks on
 * that read via HandleRegistry) → `nativeClose(decoderHandle)` →
 * `registry.unregister(streamHandle)`. Window semantics: a read parked at
 * cancel surfaces IOException → sentinel -2 → AVERROR(EIO); a read beginning
 * after close hits the read-after-close guard → -1 → AVERROR_EOF. No
 * callback arrives after the registry entry is removed.
 *
 * No decode policy. No lifecycle. No state machine.
 */
object FfmpegNativeBridge {
    private const val LIB_NAME = "voxmachina_ffmpeg"

    @Volatile
    private var loadAttempted = false

    @Volatile
    private var loaded = false

    @Volatile
    private var loadErrorMessage: String = ""

    private fun ensureLoaded(): Boolean {
        if (loadAttempted) return loaded
        synchronized(this) {
            if (loadAttempted) return loaded
            loaded = runCatching {
                System.loadLibrary(LIB_NAME)
                true
            }.getOrElse { throwable ->
                Log.e(LIB_NAME, "native-lib-load-failed-permanently", throwable)
                loadErrorMessage = throwable.message.orEmpty()
                false
            }
            loadAttempted = true
            return loaded
        }
    }

    /**
     * Wraps a native call with exception handling. Returns [defaultValue] on any
     * Throwable raised by [block]. The [onError] hook fires inside the catch arm
     * before the default value is returned — it MUST NOT throw; wrap any IO or
     * side-effect in `runCatching`. Default is a no-op lambda, so existing call
     * sites that pass only `defaultValue` + trailing `block` compile unchanged
     * and incur zero allocation cost (default `{}` is a singleton).
     *
     * Non-nullable function type is required because `safeNative` is `inline`;
     * Kotlin forbids nullable inline-function parameters without `noinline`,
     * which would defeat the inlining contract.
     */
    private inline fun <T> safeNative(
        defaultValue: T,
        onError: (Throwable) -> Unit = {},
        block: () -> T,
    ): T {
        return runCatching { block() }.getOrElse { throwable ->
            if (loadErrorMessage.isBlank()) {
                loadErrorMessage = throwable.message.orEmpty()
                    .ifBlank { "ffmpeg_native_call_failed" }
            }
            onError(throwable)
            defaultValue
        }
    }

    /**
     * The decode-loop calls a JVM test answers in place of the native library, which does not load
     * on a plain JVM. Null in production, where every call goes to the native method.
     */
    internal interface DecodeCalls {
        fun readFrames(handle: Long, maxFrames: Int): FfmpegNativeReadResult?
        fun readFramesInteger(handle: Long, maxFrames: Int): FfmpegNativeIntegerReadResult?
        fun seekToFrame(handle: Long, framePosition: Long): Boolean
        fun endReason(handle: Long): Int
    }

    @androidx.annotation.VisibleForTesting
    @Volatile
    internal var decodeCallsForTest: DecodeCalls? = null

    fun isAvailable(): Boolean {
        if (!ensureLoaded()) return false
        return safeNative(defaultValue = false) { nativeIsAvailable() }
    }

    /**
     * Open from a detached file descriptor. Takes ownership of [fd].
     * Returns opaque handle, or 0L on failure.
     *
     * FD ownership contract: see class-level KDoc — native owns on the normal
     * path; the bridge reclaims on the pre-entry VM-throwable path.
     */
    fun openFromFd(fd: Int): Long {
        if (fd < 0) return 0L
        if (!ensureLoaded()) {
            // Close the detached FD to prevent leak — native layer won't take ownership.
            closeDetachedFd(fd)
            return 0L
        }
        return safeNative(
            defaultValue = 0L,
            onError = {
                // VM-level throwable before nativeOpenFromFd entered C++ — native
                // did NOT take ownership; reclaim the detached FD here.
                // (UnsatisfiedLinkError, NoClassDefFoundError, OutOfMemoryError
                // mid-JNI-frame-allocation, etc.)
                closeDetachedFd(fd)
            },
        ) { nativeOpenFromFd(fd) }
    }

    /**
     * [openFromFd] without the chained-Ogg map: the single-link open base
     * runs, for a caller that only asks whether a frame decodes. Its only caller is the mount witness
     * probe ([com.voxmachinaaudio.player.data.saf.MountWitnessCoordinator]). Same fd ownership and
     * failure handling as [openFromFd].
     */
    fun openFromFdSingleLink(fd: Int): Long {
        if (fd < 0) return 0L
        if (!ensureLoaded()) {
            // Close the detached FD to prevent leak — native layer won't take ownership.
            closeDetachedFd(fd)
            return 0L
        }
        return safeNative(
            defaultValue = 0L,
            onError = {
                // VM-level throwable before nativeOpenFromFdSingleLink entered C++ — native did NOT take
                // ownership; reclaim the detached FD here.
                closeDetachedFd(fd)
            },
        ) { nativeOpenFromFdSingleLink(fd) }
    }

    private fun closeDetachedFd(fd: Int) {
        if (fd < 0) return
        runCatching { android.os.ParcelFileDescriptor.adoptFd(fd).close() }
    }

    /**
     * Open from a Kotlin-side [StreamHandleRegistry] handle.
     *
     * [streamHandle] is an opaque numeric key into the registry — NOT a raw JNI object ref.
     * Native allocates an FFmpeg AVIO context whose read/seek callbacks bounce through
     * [com.voxmachinaaudio.player.network.stream.StreamHandleBridge] via the
     * inverted-callback pattern.
     *
     * Returns opaque decoder handle (> 0) on success, or 0L on failure.
     * On failure, call [lastError] for the error string.
     *
     * Stream ownership contract: [close] must be called on the returned handle before
     * [StreamHandleRegistry.unregister] is called on [streamHandle]. See [HttpPcmStreamSource].
     */
    fun openFromStream(streamHandle: Long): Long {
        if (streamHandle == 0L) return 0L
        if (!ensureLoaded()) return 0L
        return safeNative(defaultValue = 0L) { nativeOpenFromStream(streamHandle) }
    }

    fun getSourceInfo(handle: Long): FfmpegNativeSourceInfo? {
        if (handle == 0L) return null
        if (!ensureLoaded()) return null
        return safeNative(defaultValue = null) { nativeGetSourceInfo(handle) }
    }

    fun readFrames(handle: Long, maxFrames: Int): FfmpegNativeReadResult? {
        if (handle == 0L) return null
        decodeCallsForTest?.let { return it.readFrames(handle, maxFrames) }
        if (!ensureLoaded()) return null
        if (maxFrames <= 0) return null
        return safeNative(defaultValue = null) { nativeReadFrames(handle, maxFrames) }
    }

    /**
     * Whether this decoder handle is eligible for integer bypass.
     * Settled at open time (Law T4). False for float-native codecs
     * (MP3, AAC, Vorbis, Opus) — they decode to float internally.
     *
     * Also false on a zero handle or unloaded library, so false is not proof of float. In this
     * bridge's readers only `stateEncoding` (WavPack) reads false as float, from a live opened source.
     */
    fun isIntegerEligible(handle: Long): Boolean {
        if (handle == 0L) return false
        if (!ensureLoaded()) return false
        return safeNative(defaultValue = false) { nativeIsIntegerEligible(handle) }
    }

    /**
     * Integer bypass: read decoded frames as raw PCM bytes at source bit depth.
     * No float conversion. Bytes are little-endian, interleaved by channel.
     *
     * Returns null on error, if handle is invalid, or if codec is not
     * integer-eligible (float-native codecs like MP3/AAC/Vorbis/Opus).
     */
    fun readFramesInteger(handle: Long, maxFrames: Int): FfmpegNativeIntegerReadResult? {
        if (handle == 0L) return null
        decodeCallsForTest?.let { return it.readFramesInteger(handle, maxFrames) }
        if (!ensureLoaded()) return null
        if (maxFrames <= 0) return null
        return safeNative(defaultValue = null) { nativeReadFramesInteger(handle, maxFrames) }
    }

    fun seekToFrame(handle: Long, framePosition: Long): Boolean {
        if (handle == 0L) return false
        decodeCallsForTest?.let { return it.seekToFrame(handle, framePosition.coerceAtLeast(0L)) }
        if (!ensureLoaded()) return false
        return safeNative(defaultValue = false) {
            nativeSeekToFrame(handle, framePosition.coerceAtLeast(0L))
        }
    }

    fun close(handle: Long) {
        if (handle == 0L) return
        if (!ensureLoaded()) return
        safeNative(defaultValue = false) { nativeClose(handle) }
    }

    /**
     * The handle's end-of-stream reason: [END_REASON_NONE], or [END_REASON_SHAPE_CHANGED] when the
     * stream ended where a decoded frame changed layout, format, rate or depth from the first
     * frame. Cleared by [seekToFrame]. [END_REASON_NONE] on a zero handle or unloaded library.
     */
    fun endReason(handle: Long): Int {
        if (handle == 0L) return END_REASON_NONE
        decodeCallsForTest?.let { return it.endReason(handle) }
        if (!ensureLoaded()) return END_REASON_NONE
        return safeNative(defaultValue = END_REASON_NONE) { nativeGetEndReason(handle) }
    }

    /**
     * The sample count of the TrueHD, MLP or DTS stream at [fd], read without decoding
     * every unit through the payload witness's packet walk, each
     * counted by the parser's unit size at the rate the decoder outputs. Takes ownership of [fd]
     * (native closes it on every path; the bridge reclaims it on the pre-entry throwable path). Null
     * when the stream is none of the three, or on any open or read error: never a partial count. One caller, the
     * library scan's `MediaAnnalist.extractViaFfmpegUri` through
     * [com.voxmachinaaudio.player.data.SourceFidelityProbe.countRawStreamSamples].
     */
    fun countRawStreamSamples(fd: Int): Long? {
        if (fd < 0) return null
        if (!ensureLoaded()) {
            closeDetachedFd(fd)
            return null
        }
        val samples = safeNative(defaultValue = -1L, onError = { closeDetachedFd(fd) }) {
            nativeCountRawStreamSamples(fd)
        }
        return samples.takeIf { it > 0L }
    }

    const val END_REASON_NONE = 0
    const val END_REASON_SHAPE_CHANGED = 1

    fun lastError(): String {
        if (!ensureLoaded()) {
            return loadErrorMessage.ifBlank { "ffmpeg_native_unavailable" }
        }
        val nativeError = safeNative(defaultValue = "") { nativeGetLastError() }
        return nativeError.ifBlank { loadErrorMessage }
    }

    @JvmStatic
    private external fun nativeIsAvailable(): Boolean

    @JvmStatic
    private external fun nativeOpenFromFd(fd: Int): Long

    @JvmStatic
    private external fun nativeOpenFromFdSingleLink(fd: Int): Long

    /**
     * Native entry point for stream-backed open.
     * Registered in ffmpeg_decoder_jni.cpp as
     * `Java_com_voxmachinaaudio_player_audio_decode_FfmpegNativeBridge_nativeOpenFromStream`.
     */
    @JvmStatic
    private external fun nativeOpenFromStream(streamHandle: Long): Long

    @JvmStatic
    private external fun nativeGetSourceInfo(handle: Long): FfmpegNativeSourceInfo?

    @JvmStatic
    private external fun nativeReadFrames(handle: Long, maxFrames: Int): FfmpegNativeReadResult?

    @JvmStatic
    private external fun nativeIsIntegerEligible(handle: Long): Boolean

    @JvmStatic
    private external fun nativeReadFramesInteger(handle: Long, maxFrames: Int): FfmpegNativeIntegerReadResult?

    @JvmStatic
    private external fun nativeSeekToFrame(handle: Long, framePosition: Long): Boolean

    @JvmStatic
    private external fun nativeClose(handle: Long): Boolean

    @JvmStatic
    private external fun nativeGetEndReason(handle: Long): Int

    @JvmStatic
    private external fun nativeCountRawStreamSamples(fd: Int): Long

    @JvmStatic
    private external fun nativeGetLastError(): String
}

/**
 * Stream info returned by the native FFmpeg bridge.
 *
 * ReplayGain fields:
 * The four RG floats use [Float.NaN] as the null sentinel — 0.0f is a valid gain value.
 * Opus files always have all four fields as NaN: FFmpeg applies the Opus ID header
 * output_gain automatically (RFC 7845); the C++ gate prevents double-application.
 * Kotlin-side conversion to nullable occurs at [FfmpegPcmSource] via
 * [com.voxmachinaaudio.player.audio.diagnostics.ReplayGainTagParser.fromNativeFloats].
 *
 * JNI constructor order: codecName, containerFormat, sampleRate, channels, totalFrames,
 * durationUs, bitDepth, initialPadding, trailingPadding, bitrateBps,
 * rgTrackGainDb, rgAlbumGainDb, rgTrackPeakLinear, rgAlbumPeakLinear,
 * title, artist, album, year (boxed Integer, nullable), profile.
 * The JNI signature string in ffmpeg_decoder_jni.cpp MUST stay in lockstep:
 *   (Ljava/lang/String;Ljava/lang/String;IIJJIIIIFFFFLjava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/Integer;I)V
 *
 * Tag fields appended.
 * Empty-string sentinel = tag absent. `year` is `Int?` — null = absent or unparseable.
 */
data class FfmpegNativeSourceInfo(
    val codecName: String,
    val containerFormat: String,
    val sampleRate: Int,
    val channels: Int,
    val totalFrames: Long,
    val durationUs: Long,
    val bitDepth: Int,
    val initialPadding: Int,
    val trailingPadding: Int,
    val bitrateBps: Int,
    /** Track gain in dB. [Float.NaN] if tag absent, malformed, or Opus codec. */
    val rgTrackGainDb: Float,
    /** Album gain in dB. [Float.NaN] if tag absent, malformed, or Opus codec. */
    val rgAlbumGainDb: Float,
    /** Track peak (linear). [Float.NaN] if tag absent, malformed, or Opus codec. */
    val rgTrackPeakLinear: Float,
    /** Album peak (linear). [Float.NaN] if tag absent, malformed, or Opus codec. */
    val rgAlbumPeakLinear: Float,
    /** Title tag. Empty string = tag absent. */
    val title: String = "",
    /** Artist tag. Empty string = tag absent. */
    val artist: String = "",
    /** Album tag. Empty string = tag absent. */
    val album: String = "",
    /** Year parsed from container date tag. Null = absent or unparseable. */
    val year: Int? = null,
    /**
     * The codec profile FFmpeg read from the first decoded frame's context (e.g. 60 for DTS-HD
     * Master Audio); -99 (FFmpeg's FF_PROFILE_UNKNOWN) when the codec reports none.
     */
    val profile: Int = PROFILE_UNKNOWN,
) {
    companion object {
        const val PROFILE_UNKNOWN = -99
    }
}

data class FfmpegNativeReadResult(
    val pcmFloatInterleaved: FloatArray,
    val frameCount: Int,
    val endOfStream: Boolean,
)

/**
 * Integer bypass result — raw PCM bytes at source bit depth, little-endian.
 * No float conversion occurred. Bytes are interleaved by channel.
 *
 * Only produced by codecs that decode to integer formats natively
 * (FLAC, ALAC, WAV, AIFF, WavPack). Float-native codecs are not eligible.
 *
 * Note: FLAC was omitted from the original list but is correctly handled
 * by the native eligibility switch at `ffmpeg_decoder_wrapper.cpp:1959-1972`
 * (S16/S32 sample formats).
 */
data class FfmpegNativeIntegerReadResult(
    val pcmBytes: ByteArray,
    val frameCount: Int,
    val sampleRate: Int,
    val channels: Int,
    val bitDepth: Int,
    val bytesPerSample: Int,
    val presentationTimeUs: Long,
    val endOfStream: Boolean,
)
