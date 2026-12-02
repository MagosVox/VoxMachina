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

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.DeadObjectException
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.RemoteException
import android.os.SharedMemory
import android.util.Log
import androidx.annotation.VisibleForTesting
import com.voxmachinaaudio.player.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Main-process client for the `:tagworker` cross-process worker.
 * Binds [TagWorkerService],
 * dispatches capture/write requests over the [ITagWorkerService] AIDL
 * contract, and enforces the bounded IPC watchdog.
 * **Stateless caller discipline:** this class
 * holds ONLY IPC-connection bookkeeping (the bound service reference, the
 * cached worker pid, the death recipient) — the write-lock, the DB
 * writes, and the two-round-trip capture→commit→write orchestration all
 * live in whatever caller uses this client; NOT here.
 *
 * ## fd custody vs `jni.fd5` (`Doctrine/jni_fd_ownership_charter.md`)
 *
 * *(The ratified text is `jni.fd5`'s Synchronous-transport corollary, Doctrine/jni_fd_ownership_charter.md.)*
 *
 * [captureCompleteTag] and [writeTag] use a SYNCHRONOUS (two-way) AIDL
 * call, not a oneway-dispatch-plus-callback. The corollary rules a
 * synchronous transport doctrinally sufficient by a different mechanism
 * than the literal "close BEFORE the receiver's native use" ordering
 * `jni.fd5`'s base text states for an asynchronous dispatch:
 *
 * - The calling coroutine is fully parked inside the Binder transaction for
 *   the call's ENTIRE duration. Main-process code therefore provably issues
 *   NO fd operation on the passed [ParcelFileDescriptor] while the worker is
 *   using it — no concurrent *access* is possible on either side, only
 *   concurrent *openness*, which is not itself the race `jni.fd5` forbids.
 * - The passed [ParcelFileDescriptor] is closed in a `finally` on EVERY
 *   return path the instant the synchronous call returns (success, failure,
 *   or a thrown [RemoteException]) — main never retains a live copy past
 *   dispatch.
 * - A literal happens-before ordering ("main's close" strictly ahead of
 *   "worker's first native touch") is NOT required for a blocking
 *   transport: a blocked caller cannot execute a close statement before the
 *   callee it awaits returns. The two-phase "take-ownership + ack" handshake
 *   that WOULD give a real happens-before was considered and declined:
 *   the simpler synchronous form (fewer round-trips, no added
 *   state machine) is the cleaner and correct choice.
 *
 * This client ships the simpler synchronous design. Nothing
 * downstream of Phase B depends on the stronger literal-ordering guarantee.
 *
 * ## Watchdog — bounded IPC timeout
 *
 * A SIGSEGV mid-transaction throws [DeadObjectException]/[RemoteException]
 * synchronously and FAST — caught below and surfaced as [WorkerCrashed].
 * A HANG (taglib looping on a pathological file, an IPC deadlock) does
 * NOT throw; nothing unblocks the underlying Binder thread on its own.
 * [withTimeoutOrNull] bounds the CALLER's wait, but coroutine cancellation
 * cannot interrupt a blocked `transact()` call — so on timeout this
 * client explicitly [Process.killProcess]es the worker (by its
 * self-reported pid, cached at bind time via [ITagWorkerService.getWorkerPid]),
 * which forces the kernel to resolve the stranded transaction with a
 * dead-reply; the CALLER has already moved on with a bounded
 * [WorkerTimedOut] outcome and never blocks past [timeoutMs] regardless
 * of what the worker is doing. This is the mechanism the
 * "hang → kill → release [the lock, in the caller's own finally]" model
 * assumes.
 *
 * ## Death-detection paths clear bind state AND unbind
 *
 * Three independent signals can observe the worker's death: [deathRecipient]
 * (the `linkToDeath` callback), [ServiceConnection.onServiceDisconnected],
 * and a [RemoteException] caught directly at a call site
 * ([captureCompleteTag]/[writeTag]/[debugCrashWorker]). ALL of them route
 * through [clearBindStateOnDeath], which — beyond clearing the cached
 * [boundService]/[workerPid] — also `unbindService`s and nulls
 * [connection]. Without the unbind, the NEXT [ensureBound] call would build
 * an entirely new [ServiceConnection] and re-bind while the old
 * registration remains live with the framework: a leaked binding on every
 * crash-respawn, and a latent hazard if the leaked connection's own
 * `onServiceConnected` fires later and stomps [boundService] out from under
 * a fresher bind. [ensureBound] additionally serializes bind attempts
 * through [bindMutex] so two concurrent callers can never both observe
 * `boundService == null` and each construct+register their own
 * [ServiceConnection].
 */
class TagWorkerClient(private val appContext: Context) {

    private companion object {
        const val TAG = "TagWorkerClient"
        const val DEFAULT_TIMEOUT_MS = 15_000L
    }

    sealed class CaptureOutcome {
        data class Success(val blob: ByteArray) : CaptureOutcome()
        data object Failed : CaptureOutcome()
        data object WorkerCrashed : CaptureOutcome()
        data object WorkerTimedOut : CaptureOutcome()

        /**
         * A [SharedMemory] allocation or
         * map failure — either the worker packing its capture result, or
         * this client unpacking the worker's returned region. Distinct
         * from [WorkerCrashed] (a genuine process death) and from [Failed]
         * (an ordinary native parse failure) — a transport-layer failure
         * only, on a call whose native capture itself may have succeeded.
         */
        data object TransportFailure : CaptureOutcome()
    }

    sealed class WriteOutcome {
        data object Success : WriteOutcome()
        data object Failed : WriteOutcome()
        data object WorkerCrashed : WriteOutcome()
        data object WorkerTimedOut : WriteOutcome()

        /** Mirrors [CaptureOutcome.TransportFailure] for the write direction. */
        data object TransportFailure : WriteOutcome()
    }

    /**
     * Terminal outcome of [mergeTagBlobs] ("field-level
     * revert"). Same five-way shape as [CaptureOutcome]/[WriteOutcome];
     * [Success] carries the merged blob (a [captureCompleteTag]-shaped
     * blob [writeTag] can consume directly, per `taglib_native_bridge.h`'s
     * `MergeTagBlobs` contract).
     */
    sealed class MergeOutcome {
        data class Success(val blob: ByteArray) : MergeOutcome()
        /** Native merge failed: a malformed/truncated blob on either side,
         *  or a `TagKind` mismatch between [currentBlob]/[backupBlob]. */
        data object Failed : MergeOutcome()
        data object WorkerCrashed : MergeOutcome()
        data object WorkerTimedOut : MergeOutcome()
        /** Mirrors [CaptureOutcome.TransportFailure] — a SharedMemory
         *  pack/unpack failure on any of this call's THREE regions (two
         *  inputs, one output), never conflated with a genuine merge
         *  failure or a worker crash. */
        data object TransportFailure : MergeOutcome()
    }

    private sealed class RawCapture {
        data class Ok(val result: TagCaptureResult) : RawCapture()
        data object Crashed : RawCapture()
    }

    private sealed class RawWrite {
        data class Ok(val result: TagWriteResult) : RawWrite()
        data object Crashed : RawWrite()
    }

    private sealed class RawMerge {
        data class Ok(val result: TagMergeResult) : RawMerge()
        data object Crashed : RawMerge()
    }

    private val bindLock = Any()
    private var boundService: ITagWorkerService? = null
    private var workerPid: Int = -1
    private var connection: ServiceConnection? = null

    /**
     * Serializes the bind-creation
     * section of [ensureBound] so two concurrent callers that both observe
     * `boundService == null` cannot each construct and register their own
     * [ServiceConnection].
     */
    private val bindMutex = Mutex()

    private val deathRecipient = IBinder.DeathRecipient {
        Log.w(TAG, ":tagworker binder died")
        clearBindStateOnDeath()
    }

    /**
     * The single death-detection exit
     * path — clears the cached [boundService]/[workerPid] AND unbinds +
     * nulls [connection], all under [bindLock]. Called from every place
     * this client learns the worker is gone: [deathRecipient],
     * `onServiceDisconnected`, `onBindingDied`, a caught [RemoteException]
     * in [captureCompleteTag]/[writeTag], and [debugCrashWorker]'s expected
     * post-crash [RemoteException]. Without the unbind, [ensureBound] would
     * silently leak the stale [ServiceConnection] registration on every
     * crash-respawn (each subsequent call binds a NEW connection while the
     * old one remains registered with the framework, forever).
     */
    private fun clearBindStateOnDeath() {
        val staleConnection = synchronized(bindLock) {
            boundService = null
            workerPid = -1
            val c = connection
            connection = null
            c
        }
        staleConnection?.let { c ->
            runCatching { appContext.unbindService(c) }
                .onFailure { Log.w(TAG, "unbindService failed while clearing dead-worker bind state", it) }
        }
    }

    /**
     * Binds [TagWorkerService] if not already bound, and returns the live
     * [ITagWorkerService] — or `null` if the bind itself did not
     * complete within [timeoutMs] (a distinct, earlier bound than the
     * per-operation timeout below; a stuck bind fails fast the same way
     * a stuck call does).
     */
    private suspend fun ensureBound(timeoutMs: Long): ITagWorkerService? {
        synchronized(bindLock) { boundService?.let { return it } }
        return bindMutex.withLock {
            // Re-check after acquiring the mutex: another caller may have
            // completed the bind while this one was waiting — the exact
            // bind-in-flight race this mutex exists to close.
            synchronized(bindLock) { boundService?.let { return@withLock it } }
            withTimeoutOrNull(timeoutMs) {
                suspendCancellableCoroutine { cont ->
                    lateinit var conn: ServiceConnection
                    conn = object : ServiceConnection {
                        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                            val svc = ITagWorkerService.Stub.asInterface(binder)
                            try {
                                binder.linkToDeath(deathRecipient, 0)
                            } catch (e: RemoteException) {
                                Log.w(TAG, "linkToDeath failed — worker already dead?", e)
                            }
                            val pid = try {
                                svc.workerPid
                            } catch (e: RemoteException) {
                                Log.w(TAG, "getWorkerPid failed at bind", e)
                                -1
                            }
                            synchronized(bindLock) {
                                boundService = svc
                                workerPid = pid
                            }
                            if (cont.isActive) cont.resumeWith(Result.success(svc))
                        }

                        override fun onServiceDisconnected(name: ComponentName) {
                            Log.w(TAG, ":tagworker service disconnected")
                            clearBindStateOnDeath()
                        }

                        override fun onBindingDied(name: ComponentName) {
                            Log.w(TAG, ":tagworker binding died")
                            clearBindStateOnDeath()
                        }
                    }
                    synchronized(bindLock) { connection = conn }
                    val started = runCatching {
                        appContext.bindService(
                            Intent(appContext, TagWorkerService::class.java),
                            conn,
                            Context.BIND_AUTO_CREATE,
                        )
                    }.getOrDefault(false)
                    if (!started) {
                        synchronized(bindLock) { connection = null }
                        if (cont.isActive) cont.resumeWith(Result.success(null))
                    }
                }
            }
        }
    }

    /** Force-kills a hung worker (watchdog action) and clears cached bind state. */
    private fun killWorkerAndReset() {
        val pid = synchronized(bindLock) {
            val p = workerPid
            boundService = null
            workerPid = -1
            p
        }
        if (pid > 0) {
            Log.w(TAG, "watchdog: killing hung :tagworker (pid=$pid)")
            runCatching { Process.killProcess(pid) }
                .onFailure { Log.e(TAG, "killProcess failed for pid=$pid", it) }
        }
    }

    /**
     * Captures [pfd]'s complete tag block via the `:tagworker` process —
     * out-of-process mirror of [TaglibNativeBridge.captureCompleteTag].
     * Unconditionally closes [pfd] before returning (see class doc,
     * jni.fd5) — the caller MUST pass a fd it does not touch again on any
     * path afterward, matching jni.fd4's discipline extended to this
     * cross-process seam.
     *
     * SharedMemory transport: the worker returns
     * the blob via [TagCaptureResult.sharedMemory], not inline — this
     * client's own local copy is closed by [TagWorkerShmTransport.unpack]
     * unconditionally, the instant it is read.
     */
    suspend fun captureCompleteTag(
        pfd: ParcelFileDescriptor,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    ): CaptureOutcome {
        try {
            val service = ensureBound(timeoutMs) ?: return CaptureOutcome.WorkerTimedOut
            val raw = withTimeoutOrNull(timeoutMs) {
                withContext(Dispatchers.IO) {
                    try {
                        RawCapture.Ok(service.captureCompleteTag(pfd))
                    } catch (e: RemoteException) {
                        Log.w(TAG, ":tagworker died during captureCompleteTag", e)
                        clearBindStateOnDeath()
                        RawCapture.Crashed
                    }
                }
            }
            return when (raw) {
                null -> {
                    killWorkerAndReset()
                    CaptureOutcome.WorkerTimedOut
                }
                RawCapture.Crashed -> CaptureOutcome.WorkerCrashed
                is RawCapture.Ok -> {
                    val result = raw.result
                    val region = result.sharedMemory
                    when {
                        result.allocFailure -> CaptureOutcome.TransportFailure
                        !result.success || region == null -> CaptureOutcome.Failed
                        else -> {
                            val blob = TagWorkerShmTransport.unpack(region, region.size)
                            if (blob != null) CaptureOutcome.Success(blob) else CaptureOutcome.TransportFailure
                        }
                    }
                }
            }
        } finally {
            // jni.fd5 — main's local copy is discharged here unconditionally,
            // on every path (success, Failed, WorkerCrashed, WorkerTimedOut,
            // TransportFailure).
            runCatching { pfd.close() }
                .onFailure { Log.e(TAG, "pfd.close() failed in captureCompleteTag — possible leak", it) }
        }
    }

    /**
     * Writes [blob] to [pfd] via the `:tagworker` process — out-of-process
     * mirror of [TaglibNativeBridge.writeTag]. Same fd-custody discipline
     * as [captureCompleteTag]: [pfd] is unconditionally closed before
     * returning.
     *
     * SharedMemory transport: [blob] is packed into
     * a [SharedMemory] region by this client (the producer side for the
     * write direction) before dispatch. That region's own fd is closed
     * unconditionally in the same `finally` as [pfd] — packing failure
     * short-circuits to [WriteOutcome.TransportFailure] without ever
     * binding a call to the worker.
     */
    suspend fun writeTag(
        pfd: ParcelFileDescriptor,
        blob: ByteArray,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    ): WriteOutcome {
        var region: SharedMemory? = null
        try {
            val service = ensureBound(timeoutMs) ?: return WriteOutcome.WorkerTimedOut
            val packed = TagWorkerShmTransport.pack("tagworker_write_${Process.myPid()}", blob)
                ?: return WriteOutcome.TransportFailure
            region = packed
            val raw = withTimeoutOrNull(timeoutMs) {
                withContext(Dispatchers.IO) {
                    try {
                        RawWrite.Ok(service.writeTag(pfd, packed))
                    } catch (e: RemoteException) {
                        Log.w(TAG, ":tagworker died during writeTag", e)
                        clearBindStateOnDeath()
                        RawWrite.Crashed
                    }
                }
            }
            return when (raw) {
                null -> {
                    killWorkerAndReset()
                    WriteOutcome.WorkerTimedOut
                }
                RawWrite.Crashed -> WriteOutcome.WorkerCrashed
                is RawWrite.Ok -> when {
                    raw.result.allocFailure -> WriteOutcome.TransportFailure
                    raw.result.success -> WriteOutcome.Success
                    else -> WriteOutcome.Failed
                }
            }
        } finally {
            runCatching { pfd.close() }
                .onFailure { Log.e(TAG, "pfd.close() failed in writeTag — possible leak", it) }
            region?.let { r ->
                runCatching { r.close() }
                    .onFailure { Log.e(TAG, "SharedMemory close failed in writeTag — possible fd leak", it) }
            }
        }
    }

    /**
     * Merges [currentBlob]/[backupBlob] via the `:tagworker` process: field-level revert,
     * the out-of-process mirror of
     * [TaglibNativeBridge.mergeTagBlobs]. **No `pfd`** — unlike
     * [captureCompleteTag]/[writeTag], neither input is a file; both are
     * already-captured tag blobs, so there is no fd-custody concern here at
     * all (jni.fd5 does not apply — nothing but SharedMemory regions
     * crosses this call).
     *
     * SharedMemory transport (mirrors [writeTag]'s producer-side packing,
     * doubled — TWO input regions this time): [currentBlob]/[backupBlob]
     * are packed into fresh regions by this client BEFORE dispatch; both
     * are closed unconditionally in the same `finally`, exactly like
     * [writeTag]'s single input region. The merged RESULT rides back via
     * [TagMergeResult.sharedMemory] — unpacked (and thereby closed) the
     * same way [captureCompleteTag] unpacks its own return region.
     */
    suspend fun mergeTagBlobs(
        currentBlob: ByteArray,
        backupBlob: ByteArray,
        fieldCodes: IntArray,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    ): MergeOutcome {
        var currentRegion: SharedMemory? = null
        var backupRegion: SharedMemory? = null
        try {
            val service = ensureBound(timeoutMs) ?: return MergeOutcome.WorkerTimedOut

            val packedCurrent = TagWorkerShmTransport.pack("tagworker_merge_current_${Process.myPid()}", currentBlob)
                ?: return MergeOutcome.TransportFailure
            currentRegion = packedCurrent

            val packedBackup = TagWorkerShmTransport.pack("tagworker_merge_backup_${Process.myPid()}", backupBlob)
                ?: return MergeOutcome.TransportFailure
            backupRegion = packedBackup

            val raw = withTimeoutOrNull(timeoutMs) {
                withContext(Dispatchers.IO) {
                    try {
                        RawMerge.Ok(service.mergeTagBlobs(packedCurrent, packedBackup, fieldCodes))
                    } catch (e: RemoteException) {
                        Log.w(TAG, ":tagworker died during mergeTagBlobs", e)
                        clearBindStateOnDeath()
                        RawMerge.Crashed
                    }
                }
            }
            return when (raw) {
                null -> {
                    killWorkerAndReset()
                    MergeOutcome.WorkerTimedOut
                }
                RawMerge.Crashed -> MergeOutcome.WorkerCrashed
                is RawMerge.Ok -> {
                    val result = raw.result
                    val region = result.sharedMemory
                    when {
                        result.allocFailure -> MergeOutcome.TransportFailure
                        !result.success || region == null -> MergeOutcome.Failed
                        else -> {
                            val blob = TagWorkerShmTransport.unpack(region, region.size)
                            if (blob != null) MergeOutcome.Success(blob) else MergeOutcome.TransportFailure
                        }
                    }
                }
            }
        } finally {
            currentRegion?.let { r ->
                runCatching { r.close() }
                    .onFailure { Log.e(TAG, "SharedMemory close failed in mergeTagBlobs (current) — possible fd leak", it) }
            }
            backupRegion?.let { r ->
                runCatching { r.close() }
                    .onFailure { Log.e(TAG, "SharedMemory close failed in mergeTagBlobs (backup) — possible fd leak", it) }
            }
        }
    }

    /**
     * TEST-ONLY: triggers a deliberate native `abort()` inside
     * `:tagworker` (see [TagWorkerDebugCrashBridge]) to prove crash
     * isolation end-to-end. The RPC itself is expected to throw
     * [RemoteException] as the process dies mid-transaction — swallowed
     * here; the caller's real assertion is that a SUBSEQUENT
     * [captureCompleteTag]/[writeTag] call still succeeds (the worker
     * respawns on next bind) and that the calling (main) process is
     * still alive to observe it. NEVER call from production code.
     *
     * Mirrors [TagWorkerService]'s
     * server-side `BuildConfig.DEBUG` gate on this client side too — an
     * early no-op return on a release build, defense-in-depth alongside
     * the server-side [UnsupportedOperationException].
     */
    @VisibleForTesting
    suspend fun debugCrashWorker(timeoutMs: Long = DEFAULT_TIMEOUT_MS) {
        if (!BuildConfig.DEBUG) return
        val service = ensureBound(timeoutMs) ?: return
        withTimeoutOrNull(timeoutMs) {
            withContext(Dispatchers.IO) {
                try {
                    service.debugCrashNative()
                } catch (e: RemoteException) {
                    Log.i(TAG, "debugCrashWorker: expected RemoteException as worker aborts", e)
                } finally {
                    // Route through the same unbind+null-connection discipline as every other
                    // death-detection path; without it, the repeated-crash test would leak one
                    // ServiceConnection registration per crash.
                    clearBindStateOnDeath()
                }
            }
        }
        Unit
    }

    /** Unbinds and clears all cached connection state. */
    fun unbind() {
        synchronized(bindLock) {
            connection?.let { c -> runCatching { appContext.unbindService(c) } }
            connection = null
            boundService = null
            workerPid = -1
        }
    }
}
