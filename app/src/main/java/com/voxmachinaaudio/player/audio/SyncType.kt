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

package com.voxmachinaaudio.player.audio

/**
 * USB audio endpoint synchronization type.
 */
enum class SyncType {
    /** Raw 01: the data endpoint is clocked by the device, with a feedback endpoint. */
    ASYNCHRONOUS,

    /** Raw 10: the data endpoint adapts to the rate the host sends. */
    ADAPTIVE,

    /** Raw 11: the data endpoint is locked to the USB start-of-frame clock. */
    SYNCHRONOUS,

    /** Raw 00, no synchronization: a definite reading of the endpoint, not an absent one. */
    NONE
}

/**
 * Native's raw isochronous sync-type encoding (`SYNC_TYPE_ASYNC_FB` and its
 * siblings, `usb_iso_transport.cpp`). [NativeUsbByteSink.open] calls this
 * directly to build `syncTypeRaw` before crossing the JNI boundary — its
 * sole production caller.
 * `UsbIsoMath.feedbackWidthRequested`'s
 * sync-type gate has no JNI contact and compares the typed [SyncType] enum
 * directly against [SyncType.ASYNCHRONOUS] rather than calling this — the
 * raw ABI encoding belongs only at the one boundary where it is real.
 */
fun SyncType.toNativeSyncType(): Int = when (this) {
    SyncType.ASYNCHRONOUS -> 1
    SyncType.ADAPTIVE -> 2
    SyncType.SYNCHRONOUS -> 3
    SyncType.NONE -> 0
}

