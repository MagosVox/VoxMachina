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

import android.os.SharedMemory
import android.system.OsConstants
import android.util.Log

/**
 * SharedMemory-based blob transport for the `:tagworker` AIDL boundary,
 * used instead of inline `byte[]` AIDL marshalling:
 * Binder's transaction buffer is capped at roughly 1 MB, the capture must take
 * EVERY embedded picture, and album art routinely runs 1-5 MB —
 * a large capture would throw `TransactionTooLargeException`
 * (a [android.os.RemoteException] subtype), which [TagWorkerClient]
 * would mis-report as `WorkerCrashed`.
 *
 * The native bridge ([TaglibNativeBridge] / `taglib_native_bridge.cpp`)
 * is UNCHANGED — it still produces/consumes a plain `ByteArray`. Only the
 * IPC marshalling between that `ByteArray` and the AIDL wire moves through
 * a [SharedMemory] region. This object owns the pack/unpack discipline so
 * both [TagWorkerService] (worker side) and [TagWorkerClient] (main side)
 * share one implementation for both directions (capture: worker packs,
 * client unpacks; write: client packs, worker unpacks).
 *
 * fd custody — mirrors the `jni.fd5` spirit
 * (`Doctrine/jni_fd_ownership_charter.md`) for the SharedMemory region's own
 * fd, even though `jni.fd5` itself governs [android.os.ParcelFileDescriptor]
 * specifically: every path below closes what it opened, exactly once, with
 * no leak and no double-close — [pack] closes its own region on any failure
 * after allocation; [unpack] ALWAYS closes the region it was handed, success
 * or failure, in a `finally`.
 */
internal object TagWorkerShmTransport {
    private const val TAG = "TagWorkerShmTransport"

    /**
     * Producer side: allocates a [SharedMemory] region of exactly
     * `bytes.size`, write-maps it, copies [bytes] in, unmaps, and sets the
     * region permanently read-only via [SharedMemory.setProtect]
     * (defense-in-depth — from this point on nothing, including the
     * producer itself, can re-map it writable; only the receiver's
     * [unpack] read-map is possible). Returns the ready-to-marshal region,
     * or `null` on ANY allocation/map/write failure — in which case any
     * partially-allocated region is closed here, so there is never a leak
     * on the failure path.
     *
     * The caller is responsible for the region on the SUCCESS path: either
     * it crosses AIDL (worker return value / client call argument) and is
     * closed by [unpack] on the far side, or (client write-side) the
     * caller's own local copy must be closed after dispatch — see
     * [TagWorkerClient.writeTag].
     */
    fun pack(name: String, bytes: ByteArray): SharedMemory? {
        var region: SharedMemory? = null
        return try {
            val r = SharedMemory.create(name, bytes.size)
            region = r
            val buffer = r.mapReadWrite()
            try {
                buffer.put(bytes)
            } finally {
                SharedMemory.unmap(buffer)
            }
            r.setProtect(OsConstants.PROT_READ)
            r
        } catch (e: Exception) {
            Log.e(TAG, "SharedMemory pack failed for '$name' (${bytes.size} bytes)", e)
            region?.let { r -> runCatching { r.close() } }
            null
        }
    }

    /**
     * Receiver side: read-maps [region], copies exactly [size] bytes out
     * into a fresh [ByteArray], unmaps, and — on EVERY path, success or
     * failure — closes [region]. The receiver never retains the region
     * past this call; there is no separate "receiver closes later" step
     * for the unpack direction. Returns `null` on any map/read failure.
     */
    fun unpack(region: SharedMemory, size: Int): ByteArray? {
        return try {
            val buffer = region.mapReadOnly()
            try {
                val out = ByteArray(size)
                buffer.get(out)
                out
            } finally {
                SharedMemory.unmap(buffer)
            }
        } catch (e: Exception) {
            Log.e(TAG, "SharedMemory unpack failed (size=$size)", e)
            null
        } finally {
            runCatching { region.close() }
                .onFailure { Log.e(TAG, "SharedMemory region close failed — possible fd leak", it) }
        }
    }
}
