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

package com.voxmachinaaudio.player.audio.tagworker

import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SharedMemory
import android.util.Log
import com.voxmachinaaudio.player.BuildConfig

/**
 * The `:tagworker` process. Declared `android:process=":tagworker"` in `AndroidManifest.xml`; the
 * Engine's first separate process. Its entire purpose is CRASH ISOLATION: taglib is newly vendored
 * and unproven, and it parses untrusted files natively — a SIGSEGV/heap-corruption there must kill
 * ONLY this process, never main playback. See [TagWorkerClient] for the main-process caller and the
 * watchdog that makes a crash (or a hang) surface as a clean failure rather than an ANR or a
 * main-process crash.
 *
 * **Stateless:** this is a pure stateless compute worker — it touches no DB, no DataStore, no
 * consent: every method below is a pure wrapper around a single [TaglibNativeBridge] call and
 * nothing else. The two-round-trip capture→commit→write orchestration, the per-file write-lock, and
 * the post-write re-read/re-key are ALL owned by MAIN (this service's caller) — none of that lives
 * here, by design; a worker crash must never strand app-level state because the worker never HOLDS
 * app-level state.
 */
class TagWorkerService : Service() {

    private companion object {
        const val TAG = "TagWorkerService"
    }

    /**
     * Holds the [SharedMemory] region a [captureCompleteTag] call just packed, for the DURATION of the
     * enclosing Binder transaction only. The AIDL-generated `onTransact()` marshals the method's return
     * value (which dup's this region's fd into the reply [Parcel]) AFTER the method body below has
     * already returned — code this class does not control. Closing the region inside
     * [captureCompleteTag] itself would race that dup. [onTransact] below closes it immediately after
     * `super.onTransact()` returns, i.e. after the reply (with its own duped fd) has been fully
     * marshalled. A [ThreadLocal] is correct here because each Binder transaction runs on its own
     * thread-pool thread for its entire duration; there is no cross-transaction interference.
     *
     * **Shared with [mergeTagBlobs]** — that method's own output region is a reply-carried
     * [SharedMemory] too, with the exact same dup-races-return hazard, so it stores into this SAME
     * field rather than growing a second identical ThreadLocal. [onTransact] closes whatever is here
     * post-dispatch for EVERY transaction, unconditionally.
     */
    private val pendingCaptureRegion = ThreadLocal<SharedMemory?>()

    private val binder = object : ITagWorkerService.Stub() {

        override fun getWorkerPid(): Int = Process.myPid()

        /**
         * fd custody (`Doctrine/jni_fd_ownership_charter.md` jni.fd1-4,
         * extended cross-process by jni.fd5 — see [TagWorkerClient]'s
         * class doc for the full custody-chain reasoning): [pfd] here is
         * ALREADY this process's own local copy — Binder's own Parcel
         * unmarshalling performs the cross-process fd translation before
         * this method body ever runs, so no explicit dup is needed on
         * this side. `detachFd()` disarms this [ParcelFileDescriptor]
         * wrapper's close-on-finalize (without touching the underlying
         * fd) and hands the bare int straight to [TaglibNativeBridge],
         * which takes ownership at JNI entry and closes it on every
         * return path per jni.fd1/jni.fd2 — identical to every other
         * in-process JNI call site in this codebase. The process hop is
         * fully absorbed by Binder before jni.fd1-4 doctrine even
         * applies; this method adds no NEW fd-handling logic of its own.
         *
         * SharedMemory transport: the native bridge is UNCHANGED
         * — it still returns a plain `ByteArray?`. [TagWorkerShmTransport]
         * packs that blob into a fresh [SharedMemory] region here; a pack
         * failure (allocation/map, AFTER a successful native capture) is
         * reported via [TagCaptureResult.allocFailure], never conflated
         * with an ordinary parse failure. This worker's own copy of the
         * region is closed post-dispatch — see [pendingCaptureRegion] and
         * [onTransact].
         */
        override fun captureCompleteTag(pfd: ParcelFileDescriptor): TagCaptureResult {
            val rawFd = pfd.detachFd()
            val blob = TaglibNativeBridge.captureCompleteTag(rawFd)
                ?: return TagCaptureResult(success = false, sharedMemory = null, allocFailure = false)
            val region = TagWorkerShmTransport.pack("tagworker_capture_${Process.myPid()}", blob)
                ?: return TagCaptureResult(success = false, sharedMemory = null, allocFailure = true)
            pendingCaptureRegion.set(region)
            return TagCaptureResult(success = true, sharedMemory = region, allocFailure = false)
        }

        /**
         * Identical fd-custody discipline as [captureCompleteTag] for
         * [pfd]. SharedMemory transport: [blob] is the CLIENT's
         * packed region; [TagWorkerShmTransport.unpack] read-maps it,
         * copies the bytes out, and — unconditionally, in its own
         * `finally` — closes this worker's local copy. No deferred close
         * is needed here (unlike [captureCompleteTag]): this worker never
         * hands [blob] back over AIDL, so there is no reply-marshalling
         * race to protect against.
         */
        override fun writeTag(pfd: ParcelFileDescriptor, blob: SharedMemory): TagWriteResult {
            val bytes = TagWorkerShmTransport.unpack(blob, blob.size)
                ?: return TagWriteResult(success = false, allocFailure = true)
            val rawFd = pfd.detachFd()
            val ok = TaglibNativeBridge.writeTag(rawFd, bytes)
            return TagWriteResult(success = ok)
        }

        /**
         * Field-level revert. No fd/ParcelFileDescriptor
         * involved — [currentBlob]/[backupBlob] are already-captured tag
         * blobs, not files; this method's entire job is unpacking both
         * SharedMemory inputs, delegating to
         * [TaglibNativeBridge.mergeTagBlobs], and packing the result the
         * same way [captureCompleteTag] packs its own output.
         *
         * [TagWorkerShmTransport.unpack] unconditionally closes each
         * region it is handed (its own `finally`) — this worker's local
         * copies of BOTH input regions are discharged the instant they are
         * read, on every path, success or failure. An unpack failure on
         * EITHER input is reported as [TagMergeResult.allocFailure] (never
         * conflated with a genuine merge failure, which native reports as
         * an ordinary `null`). The output region follows
         * [captureCompleteTag]'s exact discipline: packed here, stashed in
         * [pendingCaptureRegion], closed by [onTransact] after the reply
         * (which dup's its fd) has been fully marshalled.
         */
        override fun mergeTagBlobs(
            currentBlob: SharedMemory,
            backupBlob: SharedMemory,
            fieldCodes: IntArray,
        ): TagMergeResult {
            val current = TagWorkerShmTransport.unpack(currentBlob, currentBlob.size)
                ?: return TagMergeResult(success = false, sharedMemory = null, allocFailure = true)
            val backup = TagWorkerShmTransport.unpack(backupBlob, backupBlob.size)
                ?: return TagMergeResult(success = false, sharedMemory = null, allocFailure = true)
            val merged = TaglibNativeBridge.mergeTagBlobs(current, backup, fieldCodes)
                ?: return TagMergeResult(success = false, sharedMemory = null, allocFailure = false)
            val region = TagWorkerShmTransport.pack("tagworker_merge_${Process.myPid()}", merged)
                ?: return TagMergeResult(success = false, sharedMemory = null, allocFailure = true)
            pendingCaptureRegion.set(region)
            return TagMergeResult(success = true, sharedMemory = region, allocFailure = false)
        }

        override fun debugCrashNative() {
            if (!BuildConfig.DEBUG) {
                throw UnsupportedOperationException(
                    "debugCrashNative is a debug-build-only crash-isolation test hook " +
                        "— never callable " +
                        "in a release build."
                )
            }
            Log.w(TAG, "debugCrashNative: deliberately aborting :tagworker (pid=${Process.myPid()}) — test-only")
            TagWorkerDebugCrashBridge.crash()
        }

        /**
         * Closes this
         * worker's own [SharedMemory] copy from a just-completed
         * [captureCompleteTag] call AFTER `super.onTransact()` returns —
         * i.e. after the AIDL reply (which dup'd this region's fd into
         * its own [Parcel]) has been fully marshalled. See
         * [pendingCaptureRegion]'s doc for why this can't happen inside
         * [captureCompleteTag] itself. Runs for every transaction (not
         * just captureCompleteTag); harmless no-op when
         * [pendingCaptureRegion] is empty.
         */
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            return try {
                super.onTransact(code, data, reply, flags)
            } finally {
                pendingCaptureRegion.get()?.let { region ->
                    runCatching { region.close() }
                        .onFailure {
                            Log.e(TAG, "worker-side SharedMemory close failed post-dispatch — possible fd leak", it)
                        }
                }
                pendingCaptureRegion.remove()
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onCreate() {
        super.onCreate()
        Log.i(TAG, "TagWorkerService created — pid=${Process.myPid()}")
    }
}
