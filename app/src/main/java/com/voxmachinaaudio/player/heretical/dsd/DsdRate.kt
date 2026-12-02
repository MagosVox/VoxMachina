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

// MIRROR: copied from audio/dsd/DsdRate.kt per charter.H1.
// Diff on DSP/transport changes.
package com.voxmachinaaudio.player.heretical.dsd

/**
 * DSD sample rate classification.
 *
 * All DSD rates are integer multiples of 44,100 Hz (44.1kHz family exclusively).
 * The [multiplier] determines the DSD generation: 64× = DSD64, 128× = DSD128, etc.
 *
 * @param bitRateHz Raw 1-bit sample rate in Hz (e.g., 2,822,400 for DSD64).
 * @param multiplier Ratio to base rate 44,100 Hz.
 * @param displayName Human-readable label for diagnostics and UI.
 */
enum class DsdRate(val bitRateHz: Long, val multiplier: Int, val displayName: String) {
    DSD64(2_822_400L, 64, "DSD64"),
    DSD128(5_644_800L, 128, "DSD128"),
    DSD256(11_289_600L, 256, "DSD256"),
    DSD512(22_579_200L, 512, "DSD512"),
    DSD1024(45_158_400L, 1024, "DSD1024"),
    DSD2048(90_316_800L, 2048, "DSD2048"),
    ;

    companion object {
        /** Resolve a [DsdRate] from a raw bit rate in Hz. Null if unrecognized. */
        fun fromBitRateHz(hz: Long): DsdRate? = entries.find { it.bitRateHz == hz }
    }
}
