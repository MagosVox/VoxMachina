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

// MIRROR: copied from audio/wavpack/WavpackDsdNativeBridge.kt per charter.H1.
// MIRRORED-AT: 2026-06-20. Package changed to heretical.wavpack; object FQN changed
// to heretical.wavpack.WavpackDsdNativeBridge.
// JNI symbols resolve to Java_com_voxmachinaaudio_player_heretical_wavpack_WavpackDsdNativeBridge_*
// (the _impl pattern in wvdsd_native_bridge.cpp).
// C1: imports zero audio.* / engine.*.
package com.voxmachinaaudio.player.heretical.wavpack

import android.os.ParcelFileDescriptor
import android.util.Log

/**
 * Bridge API surface consumed by [WavpackDecodingDsdByteSource]. Extracted as an
 * interface so the decoding source can be unit-tested on the host JVM with a fake
 * implementation — direct construction of [WavpackDecodingDsdByteSource] in tests
 * would otherwise pin the singleton [WavpackDsdNativeBridge] which requires
 * `System.loadLibrary` to exercise the multi-cycle accumulation path.
 *
 * Production code uses [WavpackDsdNativeBridge]; tests inject fakes via the
 * `@VisibleForTesting` constructor overload.
 */
interface WavpackDsdBridgeApi {
    fun readEmissionCycle(handle: Long, outBuf: ByteArray): Int
    fun seekTo(handle: Long, dsdByteOffsetPerChannel: Long): Long
    fun close(handle: Long)
    fun lastError(handle: Long): String

    /**
     * Open a WavPack-DSD file by detached file descriptor. Mirrors
     * [WavpackDsdNativeBridge.open]. Widened onto the interface so
     * [com.voxmachinaaudio.player.heretical.dsd.DsdStreamUtils.chooseDsdByteSource]
     * can accept an injected [WavpackDsdBridgeApi] and exercise its
     * open→channels-compare→refuse wiring on the host JVM with a fake, rather than
     * only the downstream [WavpackDecodingDsdByteSource] buffer math.
     *
     * @return Opaque handle (> 0) on success; 0 on failure.
     *
     * Default body returns 0L so pre-existing test fakes of this interface that
     * never call [open] (only post-open methods, constructed with an already-open
     * handle) do not need a no-op override added at every fixture site. Tests that
     * exercise [WavpackDsdNativeBridge.open] itself via
     * `DsdStreamUtils.chooseDsdByteSource`'s bridge injection override it explicitly.
     */
    fun open(detachedFd: Int, dataOffset: Long): Long = 0L

    /**
     * Retrieve the most recent native error string (no-handle form, used when
     * [open] itself returns 0 before a handle exists). Mirrors
     * [WavpackDsdNativeBridge.lastError]. Default body returns "" for the same
     * reason as [open]'s default.
     */
    fun lastError(): String = ""

    /**
     * Channel count for the opened file — the engine's own truth ("the engine is the sole authority on channel
     * count"). [WavpackDecodingDsdByteSource] sizes its emission buffer and its public
     * [WavpackDecodingDsdByteSource.channelCount] override from this value, never from
     * [com.voxmachinaaudio.player.heretical.dsd.DsdStreamInfo.channelCount] (probe
     * truth, which reads only the first physical block and cannot see a group's true
     * summed count).
     *
     * Safe to call post-[open] on every seek path — `channels_` is stable across the
     * whole native handle lifetime (there is no transient-zero window
     * mid-seek).
     *
     * @return Number of audio channels, or ≤ 0 on error / channel count not yet
     *   established.
     */
    fun channels(handle: Long): Int

    /**
     * Machine-readable native `EngineError` code for the last event on this thread.
     * Mirrors [WavpackDsdNativeBridge.lastErrorCode]. Widened onto the interface so
     * [com.voxmachinaaudio.player.heretical.dsd.DsdStreamUtils.openWvdsdByteSource]
     * can classify an `open()` failure without a real native handle — the same
     * reasoning as [open] and [lastError] above.
     *
     * @return The raw [WavpackEngineErrorCodes] value, or [WavpackEngineErrorCodes.OK]
     *   (0) when no code was recorded — NOT a success signal, see
     *   [WavpackDsdNativeBridge.lastErrorCode]'s KDoc. Default body returns `OK` for
     *   the same fixture-inertia reason [open]'s default returns 0L.
     */
    fun lastErrorCode(handle: Long): Int = WavpackEngineErrorCodes.OK
}

/**
 * Named subset of the native `EngineError` enum (`wv_file_engine.h`) that Kotlin
 * needs to discriminate — the two refusal codes an `open()` failure can carry that
 * must classify as [MultichannelWvdsdUnsupportedException] rather than a generic
 * [WavpackDsdNativeException]. NOT the full enum: Kotlin has no need for the other
 * native codes today, and mirroring all of them here would drift silently the next
 * time the native side adds one. (magic-number
 * discipline: no bare 9/10 literals at the call site.)
 *
 * Heretical mirror: same numeric contract as the sovereign
 * [com.voxmachinaaudio.player.audio.wavpack.WavpackEngineErrorCodes].
 */
object WavpackEngineErrorCodes {
    /** `EngineError::kOk` — "no code recorded for the last event", NOT success. */
    const val OK: Int = 0

    /** `EngineError::kUnsupportedChannels` — file declares no nameable speaker layout. */
    const val UNSUPPORTED_CHANNELS: Int = 9

    /** `EngineError::kGroupInconsistent` — mid-file group-integrity refusal. */
    const val GROUP_INCONSISTENT: Int = 10
}

/**
 * Thin JNI bridge to the native WavPack-DSD decoder.
 *
 * Mirrors the audio-package FlacNativeBridge lifecycle discipline: opaque handle,
 * `safeNative` wrapper, `thread_local` error string.
 * **Signature explicitly diverges from FlacNativeBridge** — [open] requires a
 * [dataOffset] because the WavPack block walker must start at byte 0 of the first
 * block (owned by the bridge), not at an arbitrary caller-supplied offset.
 *
 * ## FD ownership contract
 *
 * The native layer takes ownership of the detached FD **unconditionally on entry**
 * to [open]. On any failure path — validation, allocation, decode-init — native
 * closes the FD before returning 0. The Kotlin caller MUST NOT call [closeDetachedFd]
 * or interact with the FD after passing it to [open].
 *
 * ## Thread-local error discipline
 *
 * Every JNI entry point begins with `SetLastError("")` on the native side to prevent
 * stale errors leaking across `Dispatchers.IO` thread reuse.
 *
 * ## Handle poisoning
 *
 * When [safeNative] catches an unexpected exception, it records the error in
 * [loadErrorMessage] and returns the default value. The **caller** is responsible
 * for treating a handle of 0 as poisoned and calling [close] on any previously
 * acquired handle before the exception occurred. This bridge does not poison
 * handles autonomously — the JNI layer's `safeNative` equivalent is the native
 * bridge's error-return discipline (returns 0 / negative error code on failure).
 *
 * ## Concurrency model
 *
 * Caller is expected to call from a single thread per handle. Concurrent instances
 * on different threads are isolated via `thread_local` native error state.
 *
 * Library: `voxmachina_secundus_transport` (shared with FLAC and USB transport).
 */
object WavpackDsdNativeBridge : WavpackDsdBridgeApi {

    private const val TAG = "WavpackDsdNativeBridge"
    private const val LIB_NAME = "voxmachina_secundus_transport"

    /**
     * Multichannel ceiling for WavPack-DSD decode.
     * Matches `ChannelLayout`'s admitted set {1,2,3,6} and native `kMaxChannels`. The
     * single source of truth for the ceiling — [WavpackHeaderProbe] (sovereign,
     * unmirrored) and heretical `DsdStreamUtils.chooseDsdByteSource` both read this
     * constant rather than carrying their own numeric literal.
     */
    const val MAX_CHANNELS: Int = 6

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
     * On any [Throwable] (excluding [kotlinx.coroutines.CancellationException] which is
     * always rethrown), records the error and returns [defaultValue]. **The returned
     * [defaultValue] is indistinguishable from a real native-error return** — callers
     * MUST treat a 0-handle or negative return as suspect and call [close] on any
     * previously acquired handle to release resources. Call [lastError] for a
     * human-readable description of the failure before closing.
     */
    private inline fun <T> safeNative(defaultValue: T, block: () -> T): T =
        runCatching { block() }.getOrElse { throwable ->
            // Cooperative cancel must never be swallowed by a
            // JNI wrapper. Rethrow immediately — before the error is recorded — so
            // coroutine cancellation propagates through long-running native calls.
            if (throwable is kotlinx.coroutines.CancellationException) throw throwable
            if (loadErrorMessage.isBlank()) {
                loadErrorMessage = throwable.message.orEmpty()
                    .ifBlank { "wavpack_dsd_native_call_failed" }
            }
            defaultValue
        }

    /**
     * Close a detached file descriptor that has NOT been passed to [open].
     *
     * Provided as a safety valve for callers that must abandon an FD before
     * reaching the [open] call (e.g. pre-open validation failure). MUST NOT
     * be called after [open] — the native layer owns the FD from that point.
     */
    private fun closeDetachedFd(fd: Int) {
        if (fd < 0) return
        runCatching { ParcelFileDescriptor.adoptFd(fd).close() }
    }

    /**
     * Open a WavPack-DSD file by detached file descriptor.
     *
     * **FD ownership:** native takes the FD unconditionally on entry. On failure,
     * native closes it before returning 0. Caller MUST NOT interact with [detachedFd]
     * after this call regardless of the return value.
     *
     * @param detachedFd Detached file descriptor from
     *   `ContentResolver.openFileDescriptor(uri, "r")?.detachFd()`.
     * @param dataOffset Byte offset of the first WavPack block in the file.
     *   For standard `.wv` files this is 0. [WavpackHeaderProbe] populates
     *   [com.voxmachinaaudio.player.heretical.dsd.DsdStreamInfo.dataOffset] with
     *   the correct value.
     * @return Opaque handle (> 0) on success; 0 on failure. Call [lastError] for
     *   a human-readable failure message.
     * @throws WavpackDsdNativeException if the native call itself raises an
     *   unexpected JVM exception (wraps the underlying cause).
     */
    override fun open(detachedFd: Int, dataOffset: Long): Long {
        if (detachedFd < 0) return 0L
        if (!ensureLoaded()) {
            closeDetachedFd(detachedFd)
            return 0L
        }
        // R4-6: defensive FD close on JNI-dispatch failure. Contract is "native
        // claims FD on entry, closes on any failure before return-0." But if the
        // JNI machinery throws BEFORE nativeOpen entered (UnsatisfiedLinkError,
        // ClassNotFoundException, etc.), the FD was never claimed and leaks.
        // safeNative would swallow the throw and return 0L; we'd lose the FD.
        // Inline try/catch on nativeOpen lets us close on the never-entered case.
        return try {
            nativeOpen(detachedFd, dataOffset)
        } catch (t: Throwable) {
            android.util.Log.w("WavpackDsdNativeBridge", "nativeOpen JNI-dispatch failed; closing detached FD", t)
            closeDetachedFd(detachedFd)
            0L
        }
    }

    /**
     * Read one emission cycle of decoded DSD bytes.
     *
     * [outBuf] must be sized to exactly `channels × 4096` bytes (the fixed
     * emission-cycle size per the byte-layout handoff contract). The native
     * decoder accumulates WavPack-native variable-size blocks into a per-channel
     * 4096-byte staging buffer on the C++ side; each call to this function either
     * fills the buffer completely or returns EOF/error.
     *
     * @param handle Opaque handle from [open].
     * @param outBuf Buffer sized `channels × 4096`. Filled with decoded DSD bytes
     *   in BLOCK_PER_CHANNEL layout: `[ch0 4096B][ch1 4096B]`.
     * @return Bytes per channel emitted (positive, typically 4096) on success;
     *   0 at EOF; negative [WavpackEngineError] code on error.
     */
    override fun readEmissionCycle(handle: Long, outBuf: ByteArray): Int {
        if (handle == 0L) return -1
        if (!ensureLoaded()) return -1
        return safeNative(defaultValue = -1) { nativeReadEmissionCycle(handle, outBuf) }
    }

    /**
     * Seek to a raw-equivalent DSD per-channel byte offset.
     *
     * The native bridge walks the WavPack block index to locate the compressed
     * block enclosing the requested uncompressed offset, decodes from there, and
     * discards leading samples to land on the nearest valid position. Returns the
     * actual aligned per-channel byte offset reached.
     *
     * @param handle Opaque handle from [open].
     * @param dsdByteOffsetPerChannel Target byte offset per channel (0-based,
     *   uncompressed-equivalent). Computed by callers via DSD-rate math:
     *   `seconds × dsdBitRateHz / 8`.
     * @return Actual aligned per-channel byte offset landed on (≥ 0), or negative
     *   error code on failure.
     */
    override fun seekTo(handle: Long, dsdByteOffsetPerChannel: Long): Long {
        if (handle == 0L) return -1L
        if (!ensureLoaded()) return -1L
        return safeNative(defaultValue = -1L) { nativeSeekTo(handle, dsdByteOffsetPerChannel) }
    }

    /**
     * Close the native decoder and release all resources.
     *
     * Idempotent — safe to call multiple times on the same handle. Calling with
     * handle = 0 is a no-op.
     */
    override fun close(handle: Long) {
        if (handle == 0L) return
        if (!ensureLoaded()) return
        safeNative(defaultValue = Unit) { nativeClose(handle) }
    }

    /**
     * Channel count for the opened file.
     *
     * @return Number of audio channels, or ≤ 0 on error.
     */
    override fun channels(handle: Long): Int {
        if (handle == 0L) return 0
        if (!ensureLoaded()) return 0
        return safeNative(defaultValue = 0) { nativeChannels(handle) }
    }

    /**
     * DSD bit-rate in Hz for the opened file.
     *
     * @return DSD bit-rate (e.g. 2_822_400 for DSD64), or ≤ 0 on error.
     */
    fun dsdBitRateHz(handle: Long): Long {
        if (handle == 0L) return 0L
        if (!ensureLoaded()) return 0L
        return safeNative(defaultValue = 0L) { nativeDsdBitRateHz(handle) }
    }

    /**
     * Retrieve the most recent native error string for the calling thread.
     *
     * Thread-local (`thread_local` on native side) — each `Dispatchers.IO` thread
     * carries its own error state, isolated from concurrent handles on other threads.
     *
     * @return Human-readable error string, or empty string when no error occurred.
     */
    override fun lastError(): String {
        if (!ensureLoaded()) {
            return loadErrorMessage.ifBlank { "wavpack_dsd_native_unavailable" }
        }
        val nativeError = safeNative(defaultValue = "") { nativeGetLastError(0L).orEmpty() }
        return nativeError.ifBlank { loadErrorMessage }
    }

    /**
     * Retrieve the most recent native error string for a specific handle.
     *
     * @param handle Opaque handle from [open].
     * @return Human-readable error string, or empty string when no error.
     */
    override fun lastError(handle: Long): String {
        if (!ensureLoaded()) return loadErrorMessage.ifBlank { "wavpack_dsd_native_unavailable" }
        val nativeError = safeNative(defaultValue = "") { nativeGetLastError(handle).orEmpty() }
        return nativeError.ifBlank { loadErrorMessage }
    }

    /**
     * Retrieve the machine-readable native `EngineError` code for the last event on
     * the calling thread. Companion accessor to [lastError] — read-only diagnostic,
     * same thread-local / non-resetting contract, [handle] accepted but ignored
     * (matches the native `nativeGetLastErrorCode_impl` shape).
     *
     * **[WavpackEngineErrorCodes.OK] (0) means "no code recorded", NOT success.**
     * Callers must already know the last call failed (e.g. `open()` returned 0L)
     * before consulting this — it does not by itself signal failure.
     *
     * @return The raw native `EngineError` int. See [WavpackEngineErrorCodes] for
     *   the subset Kotlin discriminates.
     */
    override fun lastErrorCode(handle: Long): Int {
        if (!ensureLoaded()) return WavpackEngineErrorCodes.OK
        return safeNative(defaultValue = WavpackEngineErrorCodes.OK) { nativeGetLastErrorCode(handle) }
    }

    // NOTE: there is no `nativeIsAvailable` JNI entry point.
    // Availability check is `ensureLoaded()` — if the library loads, the decoder is present.

    /**
     * Open a WavPack-DSD file by detached FD.
     *
     * Native contract: FD ownership transferred unconditionally on entry.
     * Native closes FD on any failure path before returning 0.
     */
    @JvmStatic private external fun nativeOpen(detachedFd: Int, dataOffset: Long): Long

    /**
     * Read one emission cycle of decoded DSD bytes.
     *
     * [outBuf] must be exactly `channels × 4096` bytes. Returns bytes-per-channel
     * emitted (positive), 0 at EOF, or negative error code.
     */
    @JvmStatic private external fun nativeReadEmissionCycle(handle: Long, outBuf: ByteArray): Int

    /**
     * Seek to uncompressed-equivalent per-channel byte offset.
     *
     * Returns actual aligned offset reached, or negative error.
     */
    @JvmStatic private external fun nativeSeekTo(handle: Long, dsdByteOffsetPerChannel: Long): Long

    /** Idempotent close. */
    @JvmStatic private external fun nativeClose(handle: Long)

    /** Channel count for the opened handle. */
    @JvmStatic private external fun nativeChannels(handle: Long): Int

    /** DSD bit-rate Hz for the opened handle. */
    @JvmStatic private external fun nativeDsdBitRateHz(handle: Long): Long

    /**
     * Thread-local last-error retrieval. [handle] = 0 retrieves the thread-level
     * error (no handle required). Follows the `thread_local` discipline.
     */
    @JvmStatic private external fun nativeGetLastError(handle: Long): String?

    /**
     * Thread-local last-error CODE retrieval — companion to [nativeGetLastError].
     * [handle] is accepted but ignored (thread_local is per-thread, not per-handle).
     */
    @JvmStatic private external fun nativeGetLastErrorCode(handle: Long): Int
}

/**
 * Typed exception for native WavPack-DSD decoder errors surfaced across the JNI boundary.
 *
 * Thrown by [WavpackDecodingDsdByteSource] when the native bridge returns a failure
 * that cannot be represented as a normal return value — e.g. `open` returning 0 on a
 * well-formed DSD file, or `readEmissionCycle` returning a negative error code during
 * active playback. The [nativeError] string comes from [WavpackDsdNativeBridge.lastError].
 *
 * **Never thrown silently.** The session-creation layer (
 * `HereticalSessionFactory.chooseDsdByteSource`) must surface this as a playback
 * failure, not fall through to FFmpeg PCM decode.
 */
open class WavpackDsdNativeException(
    message: String,
    val nativeError: String = "",
    cause: Throwable? = null,
) : Exception(message, cause)

/**
 * Discriminates the distinct causes that can produce a
 * [MultichannelWvdsdUnsupportedException], so a catching session factory can map to
 * an individually-truthful `RejectionReason` per cause rather than one message (or
 * one boolean) trying to cover causes it does not describe.
 *
 * [LAYOUT_UNNAMEABLE] is its own cause, not a state of `causedByDivergence`: a
 * kUnsupportedChannels / kGroupInconsistent open-time refusal (no count comparison
 * ever occurs; the file simply declares no nameable speaker layout) must not map
 * to the SAME reason as a genuine probe-vs-native count divergence, or the listener
 * would see "the declared channel count does not match" text for a cause where no
 * count comparison happened at all. Three explicit values keep each message truthful.
 */
enum class MultichannelWvdsdCause {
    /**
     * Admission-time refusal — the probe declares more channels than
     * [WavpackDsdNativeBridge.MAX_CHANNELS]. Fires BEFORE the native open.
     */
    CEILING_EXCEEDED,

    /**
     * Native open()-time refusal — `kUnsupportedChannels` / `kGroupInconsistent`.
     * The file carries no nameable speaker layout (e.g. no ID_CHANNEL_INFO) or an
     * internally inconsistent channel group; native refuses to open it at all. **No
     * count comparison occurs for this cause** — there is no probe count and no
     * native count to compare, only a layout that could not be named.
     */
    LAYOUT_UNNAMEABLE,

    /**
     * Post-open refusal — the probe's admission-time channel count (first physical
     * block only) disagrees with what the native engine determines once opened (e.g.
     * a mask-absent multichannel file may read as 2ch at
     * admission but sum to a higher true count once the native engine assembles the
     * group — a ceiling check alone never catches this, since the under-reported
     * count is still ≤ ceiling). The handle is closed before this fires.
     */
    COUNT_DIVERGENCE,
}

/**
 * Thrown when a WavPack-DSD file's channel count or channel layout cannot be safely
 * established at dispatch time.
 *
 * Three firing sites — see [MultichannelWvdsdCause] for the full discrimination.
 *
 * All three fire BEFORE the native open completes usably, so the session factory can
 * map the failure to a `RejectionReason` by catching this typed subclass — no
 * message-string inspection required to know it's a multichannel-WVDSD refusal.
 *
 * [refusalCause] discriminates which of the three firing sites threw, so the caller
 * can map to three distinct, individually-truthful `RejectionReason` values instead
 * of one message that has to cover multiple causes vaguely.
 * See [MultichannelWvdsdCause.LAYOUT_UNNAMEABLE] for the open-time layout refusal.
 *
 * Must be caught BEFORE [WavpackDsdNativeException] in any catch chain.
 */
class MultichannelWvdsdUnsupportedException(
    message: String,
    val refusalCause: MultichannelWvdsdCause = MultichannelWvdsdCause.CEILING_EXCEEDED,
) : WavpackDsdNativeException(message)
