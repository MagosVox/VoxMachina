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

import android.os.Parcel
import android.os.Parcelable
import android.os.SharedMemory

/**
 * Cross-process result of [ITagWorkerService.mergeTagBlobs] (field-level revert). Mirrors
 * [TaglibNativeBridge.mergeTagBlobs]'s in-process `ByteArray?` contract as an AIDL-transportable
 * Parcelable, shaped identically to [TagCaptureResult] (same success/allocFailure dichotomy, same
 * SharedMemory-carries-the-blob transport; see that class's own KDoc for the full reasoning).
 *
 * - [success] is `false` iff [sharedMemory] is `null` and [allocFailure] is `false` — the native
 *   merge itself failed (malformed/truncated blob on either side, or a `TagKind` mismatch between
 *   the two inputs — see `taglib_native_bridge.h`'s `MergeTagBlobs` doc). [TagWorkerClient] maps
 *   this to `MergeOutcome.Failed`.
 * - [allocFailure] is `true` iff a [SharedMemory] operation failed on EITHER side of this
 *   three-region call (unpacking either of the two CLIENT-supplied input regions, or packing the
 *   merged result into a fresh output region) — a transport-layer failure, never conflated with
 *   a genuine merge failure or a worker crash. [TagWorkerClient] maps this to a dedicated
 *   `MergeOutcome.TransportFailure`, never `WorkerCrashed`.
 */
data class TagMergeResult(
    val success: Boolean,
    val sharedMemory: SharedMemory?,
    val allocFailure: Boolean,
) : Parcelable {

    constructor(parcel: Parcel) : this(
        success = parcel.readByte() != 0.toByte(),
        sharedMemory = parcel.readTypedObject(SharedMemory.CREATOR),
        allocFailure = parcel.readByte() != 0.toByte(),
    )

    override fun writeToParcel(dest: Parcel, flags: Int) {
        dest.writeByte(if (success) 1 else 0)
        dest.writeTypedObject(sharedMemory, flags)
        dest.writeByte(if (allocFailure) 1 else 0)
    }

    override fun describeContents(): Int = 0

    companion object CREATOR : Parcelable.Creator<TagMergeResult> {
        override fun createFromParcel(parcel: Parcel): TagMergeResult = TagMergeResult(parcel)
        override fun newArray(size: Int): Array<TagMergeResult?> = arrayOfNulls(size)
    }
}
