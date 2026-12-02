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

// MIRROR: copied from audio/decode/FfmpegNativeBridge.kt per charter.H1.
// Diff on DSP/transport changes.
// HERETICAL DELTA: package is heretical.decode. The external fun declarations resolve
//   to the forked heretical JNI symbols (Java_com_voxmachinaaudio_player_heretical_decode_FfmpegNativeBridge_native*)
//   automatically because the enclosing object's FQCN changed. Library name is IDENTICAL
//   ("voxmachina_ffmpeg").
// The integer path IS now forked for heretical.
//   nativeIsIntegerEligible / isIntegerEligible and nativeReadFramesInteger / readFramesInteger
//   are present. FfmpegNativeIntegerReadResult is declared as a TOP-LEVEL class (no '$' in FQCN).
// Result data classes are TOP-LEVEL (not nested) so their FQCNs contain no '$',
//   matching the literal slash-FQCNs used by FindClass in ffmpeg_decoder_jni.cpp:
//     com/voxmachinaaudio/player/heretical/decode/FfmpegNativeSourceInfo
//     com/voxmachinaaudio/player/heretical/decode/FfmpegNativeReadResult
//     com/voxmachinaaudio/player/heretical/decode/FfmpegNativeIntegerReadResult
package com.voxmachinaaudio.player.heretical.decode

import android.os.ParcelFileDescriptor
import android.util.Log

/**
 * JNI bridge to the native FFmpeg software decoder — heretical decode path.
 *
 * Mirrors [com.voxmachinaaudio.player.audio.decode.FfmpegNativeBridge] in package
 * `heretical.decode`. The external fun declarations bind to the forked
 * heretical JNI symbols automatically via the enclosing object's FQCN.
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
 * No decode policy. No lifecycle. No state machine.
 *
 * ## Integer path
 *
 * The heretical FFmpeg native symbols include `nativeIsIntegerEligible` and
 * `nativeReadFramesInteger` — forked for the heretical path (penitent integer passthrough). Both delegate to the same `_impl` helpers as the
 * engine-package block, supplying the heretical [FfmpegNativeIntegerReadResult] FQCN.
 *
 * [isIntegerEligible] determines whether the opened decoder yields integer-native PCM
 * (ALAC, WAV, AIFF, WavPack) or float-native PCM (MP3, AAC, Vorbis, Opus). Only
 * integer-eligible codecs qualify for untouched passthrough via [FfmpegIntegerPcmSource].
 * [readFramesInteger] is called by [FfmpegIntegerPcmSource]; [FfmpegPcmSource] continues
 * to use [readFrames] for the float pipeline.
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

    private fun closeDetachedFd(fd: Int) {
        if (fd < 0) return
        runCatching { ParcelFileDescriptor.adoptFd(fd).close() }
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
     * Query whether the opened decoder decodes to integer-native PCM (e.g. ALAC, WAV,
     * AIFF, WavPack). Float-native codecs (MP3, AAC, Vorbis, Opus) return false.
     *
     * Must be called after [openFromFd] returns a valid (non-zero) handle. Returns false
     * on invalid handle or native failure, so false is not proof of float; the WavPack
     * encoding is read only from a live opened source.
     *
     * This result is captured at open time and stored in [AudioSourceResult] as
     * `isIntegerEligibleDecoder`. The COMMIT passthrough-confirm gate reads that field —
     * it MUST NOT call this function a second time after the float chain is assembled,
     * because [FfmpegPcmSource] may have advanced the decoder's internal state.
     */
    fun isIntegerEligible(handle: Long): Boolean {
        if (handle == 0L) return false
        if (!ensureLoaded()) return false
        return safeNative(defaultValue = false) { nativeIsIntegerEligible(handle) }
    }

    /**
     * Read up to [maxFrames] frames of integer-native PCM from the opened decoder.
     *
     * Returns a [FfmpegNativeIntegerReadResult] containing raw PCM bytes at source bit
     * depth with no float conversion. Returns null on native error.
     *
     * Only valid for codecs where [isIntegerEligible] returns true. Calling this on a
     * float-native codec is a protocol error — native will return an error.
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
    private external fun nativeGetLastError(): String
}

/**
 * Stream info returned by the native FFmpeg bridge — heretical decode path.
 *
 * TOP-LEVEL class (not nested) so the FQCN contains no '$', matching the
 * literal slash-FQCN used by FindClass in the native JNI code:
 *   com/voxmachinaaudio/player/heretical/decode/FfmpegNativeSourceInfo
 *
 * ReplayGain fields use [Float.NaN] as the null sentinel — 0.0f is a valid gain value.
 * The four RG floats (rgTrackGainDb, rgAlbumGainDb, rgTrackPeakLinear, rgAlbumPeakLinear) ARE
 * now consumed by [FfmpegPcmSource] at open() time and carried as plain primitives to the
 * service boundary. [FfmpegPcmSource.isOpus] is derived from [codecName] at open(). PlaybackService's
 * computeRg lambda converts them to a scalar (via ReplayGainTagParser + ReplayGainScalar) outside
 * the heretical seal. No audio.* types cross the seal.
 *
 * JNI constructor order: codecName, containerFormat, sampleRate, channels, totalFrames,
 * durationUs, bitDepth, initialPadding, trailingPadding, bitrateBps,
 * rgTrackGainDb, rgAlbumGainDb, rgTrackPeakLinear, rgAlbumPeakLinear,
 * title, artist, album, year (boxed Integer, nullable), profile.
 * The JNI signature string in ffmpeg_decoder_jni.cpp MUST stay in lockstep:
 *   (Ljava/lang/String;Ljava/lang/String;IIJJIIIIFFFFLjava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/Integer;I)V
 *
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

/**
 * Float-domain read result from the native FFmpeg bridge — heretical decode path.
 *
 * TOP-LEVEL class. FQCN: com/voxmachinaaudio/player/heretical/decode/FfmpegNativeReadResult
 */
data class FfmpegNativeReadResult(
    val pcmFloatInterleaved: FloatArray,
    val frameCount: Int,
    val endOfStream: Boolean,
)

/**
 * Integer-domain read result from the native FFmpeg bridge — heretical decode path.
 *
 * TOP-LEVEL class (not nested) so the FQCN contains no '$', matching the literal
 * slash-FQCN used by FindClass in ffmpeg_decoder_jni.cpp:
 *   com/voxmachinaaudio/player/heretical/decode/FfmpegNativeIntegerReadResult
 *
 * JNI constructor signature: ([BIIIIIJZ)V
 *   pcmBytes, frameCount, sampleRate, channels, bitDepth, bytesPerSample,
 *   presentationTimeUs, endOfStream
 *
 * Field order and types are load-bearing — they must stay in lockstep with the
 * [BIIIIIJZ)V signature string in ffmpeg_decoder_jni.cpp. bytesPerSample is the
 * decoder's real stride (not bitDepth/8).
 *
 * Mirrors [com.voxmachinaaudio.player.audio.decode.FfmpegNativeIntegerReadResult]
 * in package heretical.decode.
 */
data class FfmpegNativeIntegerReadResult(
    /** Raw interleaved integer PCM bytes at source bit depth (little-endian). */
    val pcmBytes: ByteArray,
    /** Number of frames decoded in this chunk. */
    val frameCount: Int,
    /** Sample rate in Hz as reported by the decoder. */
    val sampleRate: Int,
    /** Channel count as reported by the decoder. */
    val channels: Int,
    /** Bit depth as reported by the decoder (e.g. 16, 24, 32). */
    val bitDepth: Int,
    /**
     * Bytes per sample as reported by the decoder — the real stride the decoder uses
     * to pack PCM (not bitDepth/8). A 20-bit FLAC decoder packs 3 bytes per sample
     * (S24_3LE container), though 20/8 = 2. This field is authoritative.
     */
    val bytesPerSample: Int,
    /** Presentation timestamp of the first frame in this chunk, in microseconds. */
    val presentationTimeUs: Long,
    /** True when the decoder has reached the end of the stream. */
    val endOfStream: Boolean,
)
