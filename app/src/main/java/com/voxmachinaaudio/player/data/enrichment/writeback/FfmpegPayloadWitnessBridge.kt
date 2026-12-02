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

package com.voxmachinaaudio.player.data.enrichment.writeback

import android.util.Log

/**
 * JNI bridge to the demux-only audio-payload checksum. Backs
 * [AudioPayloadWitness.Real] — see that interface's own
 * KDoc for why this reuses the FIELDED FFmpeg demuxer rather than taglib.
 *
 * Library: `voxmachina_ffmpeg` — the SAME shared library
 * [com.voxmachinaaudio.player.audio.decode.FfmpegNativeBridge] already
 * loads (a second thin JNI entry point onto an already-linked LGPL .so, not
 * a new library).
 *
 * **Main process, not `:tagworker`.** Called directly, in-process, by
 * [AudioPayloadWitness.Real] — see that class's KDoc and
 * `ffmpeg_witness_jni.cpp`'s header for the full "why main, not the worker"
 * account.
 *
 * fd ownership (jni.fd1-4): the
 * caller MUST pass a DETACHED file descriptor (e.g.
 * `ParcelFileDescriptor.detachFd()`). Ownership transfers to native code
 * the moment [checksumFromFd] enters C++; native closes the fd on every
 * return path (success or failure) — mirrors
 * [com.voxmachinaaudio.player.audio.decode.FfmpegNativeBridge.openFromFd]'s
 * identical reclaim-on-pre-entry-failure-only discipline, adapted for a
 * single-shot call instead of a long-lived decode handle.
 */
object FfmpegPayloadWitnessBridge {
    private const val LIB_NAME = "voxmachina_ffmpeg"
    private const val TAG = "FfmpegPayloadWitnessBridge"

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

    /**
     * Bridge-side pre-entry reclaim (jni.fd3): closes a detached [fd] ONLY
     * for the narrow case where native code provably never executed
     * (native lib failed to load, or the specific native symbol could not
     * be resolved). Never call after [nativeChecksumFromFd] has actually
     * been reached — that would be a double-close hazard (jni.fd2 already
     * covers every return path past entry). Mirrors
     * [com.voxmachinaaudio.player.audio.tagworker.TaglibNativeBridge.reclaimFd]'s
     * identical `adoptFd(fd).close()` idiom.
     */
    private fun reclaimFd(fd: Int) {
        if (fd < 0) return
        runCatching { android.os.ParcelFileDescriptor.adoptFd(fd).close() }
            .onFailure { Log.e(TAG, "pre-entry fd reclaim failed for fd $fd", it) }
    }

    /**
     * Demuxes the audio stream at [fd] and returns a 64-bit checksum over
     * every audio packet's payload bytes, or `null` if the checksum could
     * not be computed (unopenable fd, undemuxable container, no audio
     * stream, native lib/symbol unavailable).
     *
     * fd ownership: [fd] MUST be a detached file descriptor (class KDoc).
     * The caller MUST NOT touch [fd] again on ANY path after calling —
     * including when this returns `null`.
     */
    fun checksumFromFd(fd: Int): Long? {
        if (fd < 0) return null
        if (!ensureLoaded()) {
            reclaimFd(fd)  // native never entered — jni.fd3 pre-entry reclaim
            return null
        }
        return try {
            nativeChecksumFromFd(fd)
        } catch (t: UnsatisfiedLinkError) {
            // No native statement executed — fd was never closed native-side.
            Log.e(TAG, "native symbol resolution failed for checksumFromFd(fd=$fd)", t)
            reclaimFd(fd)
            null
        } catch (t: Throwable) {
            // Native WAS entered — per jni.fd1/jni.fd2 it already closed fd
            // on its own return path. Do NOT touch fd here.
            Log.e(TAG, "native call failed for checksumFromFd(fd=$fd): ${t.message}", t)
            null
        }
    }

    fun lastError(): String {
        if (!ensureLoaded()) return "ffmpeg_witness_native_unavailable"
        return runCatching { nativeGetLastError() }.getOrDefault("")
    }

    @JvmStatic
    private external fun nativeChecksumFromFd(fd: Int): Long?

    @JvmStatic
    private external fun nativeGetLastError(): String
}
