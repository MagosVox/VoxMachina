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

/**
 * Cross-process result of [ITagWorkerService.writeTag].
 * Mirrors
 * [TaglibNativeBridge.writeTag]'s in-process `Boolean` contract.
 *
 * [allocFailure] (SharedMemory transport):
 * `true` iff the WORKER's own read-map of the CLIENT-supplied
 * [android.os.SharedMemory] blob region failed — a transport-layer
 * failure, distinct from an ordinary write failure ([success]=false,
 * [allocFailure]=false) and from a genuine worker crash (never reaches
 * this Parcelable; surfaces as [android.os.RemoteException] at the AIDL
 * call site instead). [TagWorkerClient] maps this field to a dedicated
 * `WriteOutcome.TransportFailure`, never `WorkerCrashed`.
 */
data class TagWriteResult(
    val success: Boolean,
    val allocFailure: Boolean = false,
) : Parcelable {

    constructor(parcel: Parcel) : this(
        success = parcel.readByte() != 0.toByte(),
        allocFailure = parcel.readByte() != 0.toByte(),
    )

    override fun writeToParcel(dest: Parcel, flags: Int) {
        dest.writeByte(if (success) 1 else 0)
        dest.writeByte(if (allocFailure) 1 else 0)
    }

    override fun describeContents(): Int = 0

    companion object CREATOR : Parcelable.Creator<TagWriteResult> {
        override fun createFromParcel(parcel: Parcel): TagWriteResult = TagWriteResult(parcel)
        override fun newArray(size: Int): Array<TagWriteResult?> = arrayOfNulls(size)
    }
}
