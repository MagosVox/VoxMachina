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

package com.voxmachinaaudio.player.audio.luminous

/**
 * The Luminous ring's wire format, mirrored from native `luminous_ring.h` (kFormatVersion = 2). The native header is
 * the source of truth; a version bump there must bump [FORMAT_VERSION] here (the reader refuses a mismatch).
 *
 * All multi-byte fields are little-endian. One copy-out buffer holds [HEADER_BYTES] of header followed by
 * `entryCount` entries of [ENTRY_BYTES] each.
 */
internal object LuminousRingFormat {
    const val FORMAT_VERSION = 2
    const val HEADER_BYTES = 128
    const val ENTRY_BYTES = 64
    /** The fixed time span ACROSS THE SCREEN (native kScreenMillis), drawn as [SCREEN_POINTS] points. */
    const val SCREEN_MILLIS = 21L
    const val SCREEN_POINTS = 168L

    /** One entry = one drawn point: 21 ms / 168 = 125 microseconds (native kSliceMicros). */
    const val SLICE_MICROS = 125L

    /** Ring capacity in entries (native kRingCapacity): 2.048 s of points. */
    const val RING_CAPACITY = 16384
    /** The reader's lease: with no read for this long the producer disarms itself (native kLeaseNs). */
    const val LEASE_NS = 500_000_000L

    const val H_VERSION = 0          // u32
    const val H_ENTRY_COUNT = 4      // u32
    const val H_FLAGS = 8            // u32 (COPY_*)
    const val H_EPOCH = 12           // u32 current ring epoch
    const val H_NEXT_SEQ = 16        // u64 pass to the next call
    const val H_HEAD_SEQ = 24        // u64 entries published so far
    const val H_OWNER_TOKEN = 32     // u32
    const val H_OWNER_ROUTE = 36     // u32
    const val H_PRES_EPOCH = 40      // u32
    const val H_PRES_KIND = 44       // u8
    const val H_PRES_PLAYING = 45    // u8
    const val H_PRES_ROUTE = 46      // u8
    const val H_PRES_VALID = 47      // u8
    const val H_PRES_SPS = 48        // u32 stamps per second
    const val H_PRES_HEARD_STAMP = 56 // u64
    const val H_PRES_AT_NS = 64      // u64 CLOCK_MONOTONIC ns (System.nanoTime base)
    const val H_COPIED_AT_NS = 72    // u64

    const val COPY_LAPPED = 0x01
    const val COPY_PRESENTATION_VALID = 0x02
    const val COPY_OWNED = 0x04
    const val COPY_ARMED_BY_THIS_CALL = 0x08

    const val E_INFO = 0             // route (bits 0-7) | flags (8-15) | tapped channels (16-23) | mode (24-31)
    const val E_EPOCH = 4            // u32
    const val E_STAMP = 8            // u64 content stamp: cursor of the slice's first unit (producer domain)
    const val E_SPAN = 16            // u32 the frame count (<= the grid point); the additive denominator
    const val E_MIN_L = 20           // f32
    const val E_MAX_L = 24           // f32
    const val E_MIN_R = 28           // f32
    const val E_MAX_R = 32           // f32
    const val E_SUMSQ_L = 36         // f32 sum of x^2, left
    const val E_SUMSQ_R = 40         // f32 sum of x^2, right
    const val E_SUMSQ_SIDE = 44      // f32 sum of ((L-R)/2)^2
    const val E_ZERO_CROSS = 48      // u32
    const val E_FULL_SCALE_COUNT = 52 // u32
    const val E_DSD_META = 56        // u32 DSD sub-slice count (bits 0-7) | word bytes (bits 8-15); PCM: 0
    const val E_RESERVED = 60        // u32 zero

    const val FLAG_FS_POS_L = 0x01
    const val FLAG_FS_NEG_L = 0x02
    const val FLAG_FS_POS_R = 0x04
    const val FLAG_FS_NEG_R = 0x08
    const val FLAG_PARTIAL = 0x10

    const val ROUTE_NONE = 0
    const val ROUTE_USB = 1
    const val ROUTE_AAUDIO = 2
    const val ROUTE_AUDIO_TRACK = 3

    const val MODE_PCM = 0
    const val MODE_DSD_NATIVE = 1
    const val MODE_DSD_DOP = 2
    const val MODE_DSD_BYTE = 3

    const val PRESENTATION_NONE = 0
    const val PRESENTATION_TIMESTAMP = 1
    const val PRESENTATION_HEAD = 2

    /** USB: content frames whose ISO URBs have completed on the wire. It leads the heard sound by the DAC's internal latency, which no descriptor declares. */
    const val PRESENTATION_WIRE = 3
}
