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

package com.voxmachinaaudio.player.audio.fingerprint

import android.util.Log

/**
 * JNI bridge to the vendored Chromaprint library (AcoustID audio
 * fingerprinting).
 *
 * Library: `voxmachina_chromaprint` — a SEPARATE dynamically-linked shared
 * library from the main transport `.so` (mirrors
 * [com.voxmachinaaudio.player.audio.decode.FfmpegNativeBridge]'s own
 * "separate shared library, LGPL dynamic linking" posture, and its
 * load-once/`safeNative` idiom, reused verbatim below) — required by
 * the per-library relink-offer rule: each LGPL native lib ships
 * standalone so a listener can substitute their own build.
 *
 * Handle-based API — mirrors
 * [com.voxmachinaaudio.player.audio.NativeResamplerBridge] /
 * [com.voxmachinaaudio.player.audio.dsd.DsdDecimatorBridge]:
 * `create()` -> opaque handle, `start()`/`feed()`/`finish()`/`getFingerprint()`
 * operate on that handle, `destroy()` frees it. The caller (
 * [ChromaprintFingerprinter]) owns the handle end to end and MUST call
 * [destroy] exactly once, even on a failed/aborted attempt.
 *
 * No decode policy, no lifecycle, no state machine — this object is a thin,
 * fail-soft wrapper over the five `external` entry points; every method
 * degrades to a safe "did nothing" return (false / null / 0L) if the native
 * library fails to load or a JNI call throws, exactly as
 * [FfmpegNativeBridge]'s `safeNative` does — a fingerprint-tap failure must
 * never destabilize the loudness decode it rides alongside (the
 * ride-along contract).
 */
object ChromaprintNativeBridge {
    private const val LIB_NAME = "voxmachina_chromaprint"
    private const val TAG = "ChromaprintNativeBridge"

    @Volatile
    private var loadAttempted = false

    @Volatile
    private var loaded = false

    private fun ensureLoaded(): Boolean {
        if (loadAttempted) return loaded
        synchronized(this) {
            if (loadAttempted) return loaded
            loaded = runCatching {
                System.loadLibrary(LIB_NAME)
                true
            }.getOrElse { throwable ->
                Log.e(TAG, "native-lib-load-failed-permanently", throwable)
                false
            }
            loadAttempted = true
            return loaded
        }
    }

    /** Wraps a native call with exception handling — mirrors
     *  [FfmpegNativeBridge]'s identical helper. Returns [defaultValue] on any
     *  Throwable raised by [block], never propagates. */
    private inline fun <T> safeNative(defaultValue: T, block: () -> T): T {
        return runCatching { block() }.getOrElse { throwable ->
            Log.e(TAG, "native call failed: ${throwable.message}", throwable)
            defaultValue
        }
    }

    /** Allocate a new Chromaprint context. Returns 0L on failure (lib
     *  unloaded, or `chromaprint_new` itself returned null). */
    fun create(): Long {
        if (!ensureLoaded()) return 0L
        return safeNative(defaultValue = 0L) { nativeCreate() }
    }

    /** Restart fingerprint computation for a new stream at [sampleRateHz] /
     *  [numChannels]. [numChannels] must be 1 or 2 per Chromaprint's own
     *  `chromaprint_start` contract — see [ChromaprintFingerprinter] for the
     *  caller-side channel-count handling. */
    fun start(handle: Long, sampleRateHz: Int, numChannels: Int): Boolean {
        if (handle == 0L || !ensureLoaded()) return false
        return safeNative(defaultValue = false) { nativeStart(handle, sampleRateHz, numChannels) }
    }

    /** Feed [length] int16 samples (interleaved, ALL channels included in
     *  the count — same units as `chromaprint_feed`'s own `size` parameter)
     *  from [pcm] starting at index 0. Returns false on native failure. */
    fun feed(handle: Long, pcm: ShortArray, length: Int): Boolean {
        if (handle == 0L || !ensureLoaded()) return false
        return safeNative(defaultValue = false) { nativeFeed(handle, pcm, length) }
    }

    /** Flush any buffered remainder. Must be called once, after the last
     *  [feed], before [getFingerprint]. */
    fun finish(handle: Long): Boolean {
        if (handle == 0L || !ensureLoaded()) return false
        return safeNative(defaultValue = false) { nativeFinish(handle) }
    }

    /** The compact base64-encoded fingerprint string — the exact form
     *  AcoustID's `/v2/lookup` expects as its `fingerprint` parameter (the
     *  scope). Null if no fingerprint could be computed (e.g. [finish] was
     *  never reached, or the stream carried too little signal). */
    fun getFingerprint(handle: Long): String? {
        if (handle == 0L || !ensureLoaded()) return null
        return safeNative(defaultValue = null) { nativeGetFingerprint(handle) }
    }

    /** Free the native context. Null-safe (handle=0 is a no-op) and
     *  idempotent from the Kotlin side's perspective — callers must still
     *  only call this once per [create] (mirrors every other handle-based
     *  bridge's ownership contract; a double-destroy is a native
     *  use-after-free, not guarded here for the same reason
     *  [com.voxmachinaaudio.player.audio.NativeResamplerBridge.nativeDestroy]
     *  isn't either — single-owner discipline lives at the call site). */
    fun destroy(handle: Long) {
        if (handle == 0L || !ensureLoaded()) return
        safeNative(defaultValue = Unit) { nativeDestroy(handle) }
    }

    @JvmStatic
    private external fun nativeCreate(): Long

    @JvmStatic
    private external fun nativeStart(handle: Long, sampleRateHz: Int, numChannels: Int): Boolean

    @JvmStatic
    private external fun nativeFeed(handle: Long, pcm: ShortArray, length: Int): Boolean

    @JvmStatic
    private external fun nativeFinish(handle: Long): Boolean

    @JvmStatic
    private external fun nativeGetFingerprint(handle: Long): String?

    @JvmStatic
    private external fun nativeDestroy(handle: Long)
}
