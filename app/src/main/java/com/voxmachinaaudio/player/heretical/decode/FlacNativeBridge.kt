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

// MIRROR: copied from audio/decode/FlacNativeBridge.kt per charter.H1.
// Diff on DSP/transport changes.
// HERETICAL DELTA: package is heretical.decode. The external fun declarations resolve
//   to the forked heretical JNI symbols (Java_com_voxmachinaaudio_player_heretical_decode_FlacNativeBridge_native*)
//   automatically because the enclosing object's FQCN changed. Library name is IDENTICAL
//   ("voxmachina_secundus_transport") — the heretical symbols live in the same .so.
// Result data classes are TOP-LEVEL (not nested) so their FQCNs contain no '$',
//   matching the literal slash-FQCNs used by FindClass in flac_decoder_jni.cpp:
//     com/voxmachinaaudio/player/heretical/decode/FlacNativeSourceInfo
//     com/voxmachinaaudio/player/heretical/decode/FlacNativeReadResult
//     com/voxmachinaaudio/player/heretical/decode/FlacNativeIntegerReadResult
// Integer path (nativeReadFramesInteger + FlacNativeIntegerReadResult) IS included because
//   the heretical FLAC symbols were forked with the integer path. The heretical decode resolver
//   only invokes the float read path at runtime.
package com.voxmachinaaudio.player.heretical.decode

import android.os.ParcelFileDescriptor
import android.util.Log

/**
 * Thin JNI bridge to the native libFLAC software decoder — heretical decode path.
 *
 * Mirrors [com.voxmachinaaudio.player.audio.decode.FlacNativeBridge] in package
 * `heretical.decode`. The external fun declarations bind to the forked
 * heretical JNI symbols automatically via the enclosing object's FQCN.
 *
 * Library: voxmachina_secundus_transport (shared with USB transport and engine FLAC bridge).
 *
 * No decode policy. No lifecycle. No state machine.
 *
 * ## FD ownership
 *
 * Native owns the FD after `nativeOpenFromFd` enters C++. The wrapper performs
 * `dup`-then-`close` of the detached FD as its first act (see
 * `flac_decoder_wrapper.cpp`); `close()` destroys the decoder on its handle.
 * Kotlin MUST NOT touch the FD after `detachFd()` on any other path.
 * Bridge-side reclaim: on the pre-entry VM-throwable path (e.g.
 * `UnsatisfiedLinkError` before `nativeOpenFromFd` executes), native did NOT
 * take ownership; the bridge reclaims the detached FD via the `safeNative`
 * `onError` hook at the `openFromFd` site.
 *
 * ## Concurrency model
 *
 * Native error state (g_flac_last_error) is `thread_local`. Each JNI thread
 * carries its own error string; concurrent FLAC decoder instances on
 * different threads are supported and isolated. JNI entry points reset the
 * thread-local error to empty at the top of every body to prevent stale-error
 * reuse across JVM thread reuse on `Dispatchers.IO`. Within a single thread,
 * callers must still serialize per-handle calls.
 */
object FlacNativeBridge {
    private const val LIB_NAME = "voxmachina_secundus_transport"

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
                loadErrorMessage = throwable.message.orEmpty().ifBlank { "flac_native_call_failed" }
            }
            onError(throwable)
            defaultValue
        }
    }

    private fun closeDetachedFd(fd: Int) {
        if (fd < 0) return
        runCatching { ParcelFileDescriptor.adoptFd(fd).close() }
    }

    fun isAvailable(): Boolean {
        if (!ensureLoaded()) return false
        return safeNative(defaultValue = false) { nativeIsFlacDecoderAvailable() }
    }

    /**
     * Open from a detached file descriptor. Takes ownership of [detachedFd].
     * Returns opaque handle, or 0L on failure.
     *
     * FD ownership contract: see class-level KDoc — native owns on the normal
     * path; the bridge reclaims on the pre-entry VM-throwable path.
     */
    fun openFromFd(detachedFd: Int): Long {
        if (detachedFd < 0) return 0L
        if (!ensureLoaded()) {
            closeDetachedFd(detachedFd)
            return 0L
        }
        return safeNative(
            defaultValue = 0L,
            onError = {
                // VM-level throwable before nativeOpenFromFd entered C++ — native
                // did NOT take ownership; reclaim the detached FD here.
                // (UnsatisfiedLinkError, NoClassDefFoundError, OutOfMemoryError
                // mid-JNI-frame-allocation, etc.)
                closeDetachedFd(detachedFd)
            },
        ) { nativeOpenFromFd(detachedFd) }
    }

    fun getSourceInfo(handle: Long): FlacNativeSourceInfo? {
        if (handle == 0L) return null
        if (!ensureLoaded()) return null
        return safeNative(defaultValue = null) { nativeGetSourceInfo(handle) }
    }

    fun readFrames(handle: Long, maxFrames: Int): FlacNativeReadResult? {
        if (handle == 0L) return null
        if (!ensureLoaded()) return null
        if (maxFrames <= 0) return null
        return safeNative(defaultValue = null) { nativeReadFrames(handle, maxFrames) }
    }

    /**
     * Integer bypass: read decoded frames as raw PCM bytes at source bit depth.
     * No float conversion. Bytes are little-endian, interleaved by channel.
     *
     * Returns null on error or if handle is invalid.
     *
     * Note: the heretical decode resolver always uses the float path ([readFrames]);
     * this method is retained for fidelity to the engine bridge mirror.
     */
    fun readFramesInteger(handle: Long, maxFrames: Int): FlacNativeIntegerReadResult? {
        if (handle == 0L) return null
        if (!ensureLoaded()) return null
        if (maxFrames <= 0) return null
        return safeNative(defaultValue = null) { nativeReadFramesInteger(handle, maxFrames) }
    }

    fun seekToUs(handle: Long, positionUs: Long): Boolean {
        if (handle == 0L) return false
        if (!ensureLoaded()) return false
        return safeNative(defaultValue = false) { nativeSeekToUs(handle, positionUs.coerceAtLeast(0L)) }
    }

    fun close(handle: Long) {
        if (handle == 0L) return
        if (!ensureLoaded()) return
        safeNative(defaultValue = false) { nativeClose(handle) }
    }

    fun lastError(): String {
        if (!ensureLoaded()) {
            return loadErrorMessage.ifBlank { "flac_native_unavailable" }
        }
        val nativeError = safeNative(defaultValue = "") { nativeGetLastError() }
        return nativeError.ifBlank { loadErrorMessage }
    }

    @JvmStatic
    private external fun nativeIsFlacDecoderAvailable(): Boolean

    @JvmStatic
    private external fun nativeOpenFromFd(detachedFd: Int): Long

    @JvmStatic
    private external fun nativeGetSourceInfo(handle: Long): FlacNativeSourceInfo?

    @JvmStatic
    private external fun nativeReadFrames(handle: Long, maxFrames: Int): FlacNativeReadResult?

    @JvmStatic
    private external fun nativeReadFramesInteger(handle: Long, maxFrames: Int): FlacNativeIntegerReadResult?

    @JvmStatic
    private external fun nativeSeekToUs(handle: Long, positionUs: Long): Boolean

    @JvmStatic
    private external fun nativeClose(handle: Long): Boolean

    @JvmStatic
    private external fun nativeGetLastError(): String
}

/**
 * Stream info returned by the native libFLAC bridge — heretical decode path.
 *
 * TOP-LEVEL class (not nested) so the FQCN contains no '$', matching the
 * literal slash-FQCN used by FindClass in the native JNI code:
 *   com/voxmachinaaudio/player/heretical/decode/FlacNativeSourceInfo
 *
 * ReplayGain fields use [Float.NaN] as the null sentinel — 0.0f is a valid gain value.
 * The four RG floats (rgTrackGainDb, rgAlbumGainDb, rgTrackPeakLinear, rgAlbumPeakLinear) ARE
 * now consumed by [FlacPcmSource] at open() time and carried as plain primitives to the service
 * boundary. PlaybackService's computeRg lambda converts them to a scalar (via ReplayGainTagParser
 * + ReplayGainScalar) outside the heretical seal. No audio.* types cross the seal.
 *
 * JNI constructor order matches exactly: containerFormat, codecName, sampleRate, channels,
 * bitDepth, totalSamples, rgTrackGainDb, rgAlbumGainDb, rgTrackPeakLinear, rgAlbumPeakLinear,
 * title, artist, album, year (boxed Integer, nullable).
 * The JNI signature string in flac_decoder_jni.cpp MUST stay in lockstep:
 *   (Ljava/lang/String;Ljava/lang/String;IIIJFFFFLjava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/Integer;)V
 *
 * Empty-string sentinel = tag absent. `year` is `Int?` — null = absent or unparseable.
 */
data class FlacNativeSourceInfo(
    val containerFormat: String,
    val codecName: String,
    val sampleRate: Int,
    val channels: Int,
    val bitDepth: Int,
    val totalSamples: Long,
    /** Track gain in dB. [Float.NaN] if tag absent or malformed. */
    val rgTrackGainDb: Float,
    /** Album gain in dB. [Float.NaN] if tag absent or malformed. */
    val rgAlbumGainDb: Float,
    /** Track peak (linear). [Float.NaN] if tag absent or malformed. */
    val rgTrackPeakLinear: Float,
    /** Album peak (linear). [Float.NaN] if tag absent or malformed. */
    val rgAlbumPeakLinear: Float,
    /** Vorbis TITLE. Empty string = tag absent. */
    val title: String = "",
    /** Vorbis ARTIST. Empty string = tag absent. */
    val artist: String = "",
    /** Vorbis ALBUM. Empty string = tag absent. */
    val album: String = "",
    /** Year parsed from Vorbis DATE. Null = tag absent or unparseable. */
    val year: Int? = null,
)

/**
 * Float-domain read result from the native libFLAC bridge — heretical decode path.
 *
 * TOP-LEVEL class. FQCN: com/voxmachinaaudio/player/heretical/decode/FlacNativeReadResult
 */
data class FlacNativeReadResult(
    val pcmFloatInterleaved: FloatArray,
    val frameCount: Int,
    val sampleRate: Int,
    val channels: Int,
    val bitDepth: Int,
    val presentationTimeUs: Long,
    val endOfStream: Boolean
)

/**
 * Integer bypass result — raw PCM bytes at source bit depth, little-endian.
 * No float conversion occurred. Bytes are interleaved by channel.
 *
 * TOP-LEVEL class. FQCN: com/voxmachinaaudio/player/heretical/decode/FlacNativeIntegerReadResult
 *
 * Retained for mirror fidelity; the heretical decode resolver uses the float path only.
 */
data class FlacNativeIntegerReadResult(
    val pcmBytes: ByteArray,
    val frameCount: Int,
    val sampleRate: Int,
    val channels: Int,
    val bitDepth: Int,
    val bytesPerSample: Int,
    val presentationTimeUs: Long,
    val endOfStream: Boolean
)
