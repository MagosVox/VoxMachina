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

// Cross-process
// contract main <-> `:tagworker`. `:tagworker` is a PURE STATELESS
// COMPUTE WORKER — every method here is a synchronous, two-way
// call that wraps a single TaglibNativeBridge invocation and
// nothing else; no orchestration, no locking, no DB/DataStore access
// lives on this side of the boundary. See TagWorkerClient.kt for the
// main-process caller, the bounded-timeout watchdog, and the jni.fd5
// fd-custody reasoning (Doctrine/jni_fd_ownership_charter.md).
//
// Synchronous (non-oneway) by design: a SIGSEGV in `:tagworker` mid-
// transaction causes the Binder driver to resolve the caller's blocked
// transact() with a DeadObjectException/RemoteException — this is the
// crash-detection mechanism TagWorkerClient relies on, and it requires
// a two-way call (a oneway call would not observe the death at the call
// site at all).
//
// The complete-tag blob crosses this
// boundary via SharedMemory (TagWorkerShmTransport), not inline byte[] —
// Binder's ~1MB transaction ceiling would otherwise throw
// TransactionTooLargeException on files with large embedded album art.
//
// Field-level revert: mergeTagBlobs is
// a pure blob<->blob native op (no fd) that
// must still run in :tagworker (same untrusted-blob-parse isolation
// rationale as every other method here), transported the same SharedMemory
// way, for TWO input blobs and one output blob.
package com.voxmachinaaudio.player.audio.tagworker;

import android.os.SharedMemory;
import com.voxmachinaaudio.player.audio.tagworker.TagCaptureResult;
import com.voxmachinaaudio.player.audio.tagworker.TagMergeResult;
import com.voxmachinaaudio.player.audio.tagworker.TagWriteResult;

interface ITagWorkerService {

    // Self-reported pid of THIS worker process, cached by TagWorkerClient
    // at bind time so a HUNG (not crashed) worker can be force-killed by
    // the watchdog (Process.killProcess requires the target pid; same-UID
    // child process, no extra permission needed).
    int getWorkerPid();

    // Wraps TaglibNativeBridge.captureCompleteTag(fd) out-of-process.
    // [pfd] fd custody: see TagWorkerClient's class doc (jni.fd5) and
    // TagWorkerService's captureCompleteTag() doc (jni.fd1-4 handoff to
    // the bridge once received here). The returned blob rides
    // TagCaptureResult.sharedMemory, not an inline byte[] — see the SharedMemory
    // note above.
    TagCaptureResult captureCompleteTag(in ParcelFileDescriptor pfd);

    // Wraps TaglibNativeBridge.writeTag(fd, blob) out-of-process. Same fd
    // custody discipline as captureCompleteTag. [blob] is a SharedMemory
    // region (TagWorkerShmTransport-packed by the client), not an inline
    // byte[] — see the SharedMemory note above.
    TagWriteResult writeTag(in ParcelFileDescriptor pfd, in SharedMemory blob);

    // Field-level revert. Wraps
    // TaglibNativeBridge.mergeTagBlobs(current, backup, fieldCodes)
    // out-of-process — pure blob<->blob, no ParcelFileDescriptor involved
    // (neither input is a file; both are already-captured tag blobs).
    // [currentBlob]/[backupBlob] are SharedMemory regions
    // (TagWorkerShmTransport-packed by the client, mirroring writeTag's
    // [blob] argument); the merged result rides TagMergeResult.sharedMemory,
    // symmetric with captureCompleteTag's return shape. [fieldCodes] are the
    // stable ints FieldRevertCodes.kt maps EnrichmentField onto.
    TagMergeResult mergeTagBlobs(
            in SharedMemory currentBlob,
            in SharedMemory backupBlob,
            in int[] fieldCodes);

    // TEST-ONLY crash-injection hook — deliberately abort()s this worker
    // process to prove the crash-isolation contract end-to-end
    // (TagWorkerCrashIsolationTest). Gated BuildConfig.DEBUG-only at the
    // TagWorkerService implementation; throws UnsupportedOperationException
    // on a release build. NEVER call outside that test.
    void debugCrashNative();
}
