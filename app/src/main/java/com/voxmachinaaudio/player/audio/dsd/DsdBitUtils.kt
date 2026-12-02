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

package com.voxmachinaaudio.player.audio.dsd

/**
 * Shared bit manipulation utilities for DSD transport paths.
 *
 * The single source of truth for the bit reversal LUT used by:
 * - [DopPacker]: LSB→MSB conversion for DoP transport (DSF sources)
 * - [DsdNativePayloadAssembler]: LSB→MSB conversion for native DSD transport (DSF sources)
 * - [DsdToPcmSource]: LSB→MSB conversion before the sovereign decimator (DSF sources)
 *
 * The native decimator (dsd_decimator.cpp) bakes its FIR LUT assuming MSB-first
 * bit order (bit 7 = earliest DSD sample in time). DoP and DSD Native transport
 * also expect MSB-first. DSF stores LSB-first (bit 0 = earliest). This LUT
 * converts LSB-first bytes to MSB-first by reversing the bit order within each byte.
 *
 * DFF sources are natively MSB-first and do not require reversal.
 */
object DsdBitUtils {

    /**
     * Bit reversal lookup table: `BIT_REVERSE[lsbByte]` = msbByte.
     *
     * Each entry maps a byte with LSB-first bit order to the equivalent
     * MSB-first byte. Example: 0x01 (00000001) → 0x80 (10000000).
     */
    val BIT_REVERSE = ByteArray(256) { i ->
        var v = i
        var r = 0
        for (b in 0 until 8) {
            r = (r shl 1) or (v and 1)
            v = v shr 1
        }
        r.toByte()
    }
}
