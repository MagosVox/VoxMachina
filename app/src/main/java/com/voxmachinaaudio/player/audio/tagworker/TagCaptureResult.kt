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
 * Cross-process result of [ITagWorkerService.captureCompleteTag].
 * Mirrors
 * [TaglibNativeBridge.captureCompleteTag]'s in-process `ByteArray?`
 * contract as an AIDL-transportable Parcelable.
 *
 * **SharedMemory transport:** the
 * complete-tag blob itself does not travel inline in this Parcelable —
 * album art routinely runs 1-5 MB and Binder's transaction buffer is
 * capped around 1 MB, so an inline `byte[]` risked
 * `TransactionTooLargeException`. [sharedMemory] carries the blob instead;
 * [TagWorkerShmTransport] owns the pack/unpack discipline. The region's own
 * [SharedMemory.getSize] is the blob length — no separate length field is
 * needed.
 *
 * - [success] is `false` iff [sharedMemory] is `null` and [allocFailure] is
 *   `false` — the same "null means no backup, write forbidden" contract
 *   the in-process bridge states (an ordinary parse failure:
 *   unopenable fd, unrecognized/fenced format, parse failure).
 * - [allocFailure] is `true` iff the WORKER's native capture SUCCEEDED but
 *   packing the resulting blob into a [SharedMemory] region failed
 *   (allocation or write-map failure) — a transport-layer failure, never
 *   conflated with a parse failure or a genuine worker crash. A genuine
 *   crash never reaches this Parcelable at all; it surfaces as a
 *   [android.os.RemoteException] at the AIDL call site instead.
 *   [TagWorkerClient] maps this field to a dedicated
 *   `CaptureOutcome.TransportFailure`, never `WorkerCrashed`.
 */
data class TagCaptureResult(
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

    companion object CREATOR : Parcelable.Creator<TagCaptureResult> {
        override fun createFromParcel(parcel: Parcel): TagCaptureResult = TagCaptureResult(parcel)
        override fun newArray(size: Int): Array<TagCaptureResult?> = arrayOfNulls(size)
    }
}
