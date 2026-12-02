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

// MIRROR: copied from audio/dsd/DstNativeBridge.kt per charter.H1.
// MIRRORED-AT: 2026-06-20. Package and object FQN changed to heretical.dsd.
// JNI symbols resolve to Java_com_voxmachinaaudio_player_heretical_dsd_DstNativeBridge_*
// (added to dst_native_bridge.cpp per Option A _impl pattern).
// charter.H1: imports zero audio.* / engine.*.
package com.voxmachinaaudio.player.heretical.dsd

import android.os.ParcelFileDescriptor
import android.util.Log

/**
 * Bridge API surface consumed by [DstDecodingDsdByteSource]. Extracted as an
 * interface so the decoding source can be unit-tested on the host JVM with a fake
 * implementation — direct construction of [DstDecodingDsdByteSource] in tests
 * would otherwise pin the singleton [DstNativeBridge] which requires
 * `System.loadLibrary` to exercise the multi-cycle accumulation path.
 *
 * Production code uses [DstNativeBridge]; tests inject fakes via the
 * `@VisibleForTesting` constructor overload.
 */
interface DstBridgeApi {
    fun readEmissionCycle(handle: Long, outBuf: ByteArray): Int
    fun seekTo(handle: Long, dsdByteOffsetPerChannel: Long): Long
    fun cancel(handle: Long)
    fun close(handle: Long)
    fun lastError(handle: Long): String
    fun channels(handle: Long): Int
    fun dsdBitRateHz(handle: Long): Long
}

/**
 * Thin JNI bridge to the native DST decoder.
 *
 * Mirrors [com.voxmachinaaudio.player.audio.wavpack.WavpackDsdNativeBridge]
 * lifecycle discipline: opaque handle, `safeNative` wrapper, `thread_local` error
 * string. **Signature mirrors WavpackDsdNativeBridge** — [open] takes a detached FD
 * and a [dataOffset] so the JNI side owns container-envelope seeking. The DST file
 * engine reads the FRM8/PROP/DST/FRTE envelope and the first DSTF sub-chunk offset
 * directly from the FD; the Kotlin caller does not pre-position the stream.
 *
 * ## FD ownership contract
 *
 * The native layer takes ownership of the detached FD **unconditionally on entry**
 * to [open]. On any failure path — validation, allocation, container-parse — native
 * closes the FD before returning 0. The Kotlin caller MUST NOT call
 * [closeDetachedFd] or interact with the FD after passing it to [open].
 *
 * ## Thread-local error discipline
 *
 * Every JNI entry point begins with `SetLastError("")` on the native side to prevent
 * stale errors leaking across `Dispatchers.IO` thread reuse.
 *
 * ## Cancellation cooperation
 *
 * [cancel] sets an `std::atomic<bool>` flag on the engine state itself (pointer-shared
 * across the JNI handle registry, visible across threads). The native decode hot loop
 * checks the flag at **frame-boundary granularity** (top of each `decode_frame()` call,
 * not per-bit). A well-formed-frame caller awaits the bounded wait of one frame's decode
 * (~13.3 ms at DSD64) after `cancel()`. Malformed-frame in-flight cases surface via
 * the typed-error path.
 *
 * ## Concurrency model
 *
 * Per-instance decoder state (filter ring buffers, P-tables, arith decoder) is owned by
 * the native DstFileEngine (dst_file_engine.h) backing each handle —
 * no singletons, no globals. The handle registry's per-entry mutex serializes operations
 * on the same handle; concurrent handles run independent decoders.
 *
 * Library: `voxmachina_secundus_transport` (shared with FLAC, WavPack-DSD, and USB
 * transport via the main SHARED .so).
 */
object DstNativeBridge : DstBridgeApi {

    private const val TAG = "DstNativeBridge"
    private const val LIB_NAME = "voxmachina_secundus_transport"

    @Volatile private var loadAttempted = false
    @Volatile private var loaded = false
    @Volatile private var loadErrorMessage: String = ""

    private fun ensureLoaded(): Boolean {
        if (loadAttempted) return loaded
        synchronized(this) {
            if (loadAttempted) return loaded
            loaded = runCatching {
                System.loadLibrary(LIB_NAME)
                true
            }.getOrElse { throwable ->
                Log.e(TAG, "native-lib-load-failed-permanently", throwable)
                loadErrorMessage = throwable.message.orEmpty()
                false
            }
            loadAttempted = true
            return loaded
        }
    }

    /**
     * Execute a native call with exception containment.
     *
     * On any [Throwable] (excluding [kotlinx.coroutines.CancellationException] which
     * is always rethrown), records the error and returns [defaultValue]. The returned
     * [defaultValue] is indistinguishable from a real native-error return — callers
     * MUST treat a 0-handle or negative return as suspect and call [close] on any
     * previously acquired handle to release resources.
     */
    private inline fun <T> safeNative(defaultValue: T, block: () -> T): T =
        runCatching { block() }.getOrElse { throwable ->
            if (throwable is kotlinx.coroutines.CancellationException) throw throwable
            if (loadErrorMessage.isBlank()) {
                loadErrorMessage = throwable.message.orEmpty()
                    .ifBlank { "dst_native_call_failed" }
            }
            defaultValue
        }

    /**
     * Close a detached file descriptor that has NOT been passed to [open].
     *
     * Safety valve for callers that must abandon an FD before reaching [open]
     * (e.g. pre-open validation failure). MUST NOT be called after [open] — the
     * native layer owns the FD from that point.
     */
    private fun closeDetachedFd(fd: Int) {
        if (fd < 0) return
        runCatching { ParcelFileDescriptor.adoptFd(fd).close() }
    }

    /**
     * Open a DST-compressed DSDIFF file by detached file descriptor.
     *
     * **FD ownership:** native takes the FD unconditionally on entry. On failure,
     * native closes it before returning 0. Caller MUST NOT interact with
     * [detachedFd] after this call regardless of the return value.
     *
     * @param detachedFd Detached file descriptor from
     *   `ContentResolver.openFileDescriptor(uri, "r")?.detachFd()`.
     * @param dataOffset Byte offset where the DSDIFF container begins (typically 0
     *   for standard `.dff` files). For a DFF embedded inside a larger container,
     *   the caller may supply the embedded offset; the file engine reads FRM8
     *   relative to this base.
     * @return Opaque handle (> 0) on success; 0 on failure. Call [lastError] for a
     *   human-readable failure message.
     */
    fun open(detachedFd: Int, dataOffset: Long): Long {
        if (detachedFd < 0) return 0L
        if (!ensureLoaded()) {
            closeDetachedFd(detachedFd)
            return 0L
        }
        return try {
            nativeOpen(detachedFd, dataOffset)
        } catch (t: Throwable) {
            Log.w(TAG, "nativeOpen JNI-dispatch failed; closing detached FD", t)
            closeDetachedFd(detachedFd)
            0L
        }
    }

    /**
     * Read one emission cycle of decoded DSD bytes.
     *
     * [outBuf] must be sized to exactly `channels × 4096` bytes. The native engine
     * accumulates decoded DST frames into per-channel ring buffers; each call fills
     * the buffer with one BLOCK_PER_CHANNEL emission cycle worth of bytes or returns
     * EOF/error.
     *
     * @param handle Opaque handle from [open].
     * @param outBuf Buffer sized `channels × 4096`. Filled in BLOCK_PER_CHANNEL
     *   layout: `[ch0 4096B][ch1 4096B]`.
     * @return Bytes per channel emitted (positive, typically 4096) on success;
     *   0 at EOF; negative DstEngineError code on error.
     */
    override fun readEmissionCycle(handle: Long, outBuf: ByteArray): Int {
        if (handle == 0L) return -1
        if (!ensureLoaded()) return -1
        return safeNative(defaultValue = -1) { nativeReadEmissionCycle(handle, outBuf) }
    }

    /**
     * Seek to a per-channel DSD byte offset. Snaps to a frame boundary ≤ target.
     *
     * Implements lazy-on-first-seek frame-boundary walk. Filter state +
     * arithmetic decoder reset per spec §10.7.2.3.1 at each frame.
     *
     * @param handle Opaque handle from [open].
     * @param dsdByteOffsetPerChannel Target per-channel byte offset (0-based,
     *   uncompressed-equivalent). Caller-side ms→bytes math: `ms × dsdBitRateHz / 8000`.
     * @return Actual aligned per-channel byte offset landed on (≥ 0), or negative
     *   error code on failure.
     */
    override fun seekTo(handle: Long, dsdByteOffsetPerChannel: Long): Long {
        if (handle == 0L) return -1L
        if (!ensureLoaded()) return -1L
        return safeNative(defaultValue = -1L) { nativeSeekTo(handle, dsdByteOffsetPerChannel) }
    }

    /**
     * Cooperative cancellation. Sets the atomic cancel flag on the engine
     * state; observed by the native decode loop at frame-boundary granularity. The
     * in-flight `readEmissionCycle` returns a negative `kCancelled` code within at
     * most one frame's worth of decode time.
     *
     * Idempotent; safe to call on an already-closed or invalid handle (no-op).
     */
    override fun cancel(handle: Long) {
        if (handle == 0L) return
        if (!ensureLoaded()) return
        safeNative(defaultValue = Unit) { nativeCancel(handle) }
    }

    /** Idempotent close. */
    override fun close(handle: Long) {
        if (handle == 0L) return
        if (!ensureLoaded()) return
        safeNative(defaultValue = Unit) { nativeClose(handle) }
    }

    /** Channel count for the opened file. Returns ≤ 0 on error. */
    override fun channels(handle: Long): Int {
        if (handle == 0L) return 0
        if (!ensureLoaded()) return 0
        return safeNative(defaultValue = 0) { nativeChannels(handle) }
    }

    /** DSD bit-rate in Hz for the opened file. Returns ≤ 0 on error. */
    override fun dsdBitRateHz(handle: Long): Long {
        if (handle == 0L) return 0L
        if (!ensureLoaded()) return 0L
        return safeNative(defaultValue = 0L) { nativeDsdBitRateHz(handle) }
    }

    /**
     * Retrieve the most recent native error string for the calling thread.
     *
     * Thread-local on the native side — each `Dispatchers.IO` thread carries its
     * own error state, isolated from concurrent handles on other threads.
     */
    fun lastError(): String {
        if (!ensureLoaded()) {
            return loadErrorMessage.ifBlank { "dst_native_unavailable" }
        }
        val nativeError = safeNative(defaultValue = "") { nativeGetLastError(0L).orEmpty() }
        return nativeError.ifBlank { loadErrorMessage }
    }

    override fun lastError(handle: Long): String {
        if (!ensureLoaded()) return loadErrorMessage.ifBlank { "dst_native_unavailable" }
        val nativeError = safeNative(defaultValue = "") { nativeGetLastError(handle).orEmpty() }
        return nativeError.ifBlank { loadErrorMessage }
    }


    /**
     * Open a DST DFF file by detached FD.
     *
     * Native contract: FD ownership transferred unconditionally on entry. Native
     * closes FD on any failure path before returning 0.
     */
    @JvmStatic private external fun nativeOpen(detachedFd: Int, dataOffset: Long): Long

    /**
     * Read one emission cycle of decoded DSD bytes. [outBuf] must be exactly
     * `channels × 4096` bytes. Returns bytes-per-channel (positive), 0 EOF, or
     * negative DstEngineError code.
     */
    @JvmStatic private external fun nativeReadEmissionCycle(handle: Long, outBuf: ByteArray): Int

    /** Seek to a per-channel byte offset; snaps to frame boundary. */
    @JvmStatic private external fun nativeSeekTo(handle: Long, dsdByteOffsetPerChannel: Long): Long

    /** Cooperative cancellation; idempotent. */
    @JvmStatic private external fun nativeCancel(handle: Long)

    /** Idempotent close. */
    @JvmStatic private external fun nativeClose(handle: Long)

    @JvmStatic private external fun nativeChannels(handle: Long): Int

    /** DSD bit-rate Hz. */
    @JvmStatic private external fun nativeDsdBitRateHz(handle: Long): Long

    /**
     * Thread-local last-error retrieval. [handle] = 0 retrieves the thread-level
     * error (no handle required). Per the `thread_local` discipline.
     */
    @JvmStatic private external fun nativeGetLastError(handle: Long): String?
}

/**
 * Typed exception for native DST decoder errors surfaced across the JNI boundary.
 *
 * Thrown by [DstDecodingDsdByteSource] and `chooseDsdByteSource` when the native
 * bridge returns a failure that cannot be represented as a normal return value —
 * e.g. `open` returning 0 on a well-formed DSD file, or `readEmissionCycle`
 * returning a negative error code during active playback. The [nativeError] string
 * comes from [DstNativeBridge.lastError].
 *
 * **Never thrown silently.** The session-creation layer surfaces this as a playback
 * failure; never falls through to FFmpeg PCM decode.
 */
open class DstDecodeFailure(
    message: String,
    val nativeError: String = "",
    cause: Throwable? = null,
) : Exception(message, cause)

/**
 * Typed surface for native-cancelled seeks.
 *
 * Distinguished from generic [DstDecodeFailure] so [DstDecodingDsdByteSource.seekTo]
 * can leave `_isExhausted = false` on cancel — a cancelled source is still readable
 * once the caller acknowledges the cancel and chooses to retry or release. The
 * `nativeError = "cancelled"` literal pins the discriminator without depending on
 * native message text.
 */
class DstSeekCancelled(message: String) :
    DstDecodeFailure(message, nativeError = "cancelled")

/**
 * Named mirror of the native `DstEngineError` enum.
 *
 * Replaces opaque magic-literal comparisons (e.g. `result == -8L`) at Kotlin
 * call sites with named branches. Values MUST stay in lockstep with the C++ enum
 * in `dst_file_engine.h`; the mapping is one-directional (Kotlin reads native
 * returns).
 *
 * Only negative native returns reach error-branch sites — success is signalled
 * by a non-negative result, not by `-kOk`. The `kOk` value is therefore omitted
 * from this enum: there is no `result == -DstNativeErrorCode.kOk.code` shape
 * that would ever be meaningful, and including it invites that mistake.
 */
internal enum class DstNativeErrorCode(val code: Long) {
    kFdInvalid(1L),
    kReadFailed(2L),
    kSeekFailed(3L),
    kContainerMalformed(4L),
    kFrameDecodeFailed(5L),
    kEofUnexpected(6L),
    kUnsupportedChannels(7L),
    kCancelled(8L),
    kMagicMismatch(9L),
    kAllocationFailed(10L),
}
