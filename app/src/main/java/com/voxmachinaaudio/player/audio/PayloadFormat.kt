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
 * Wire format for PCM samples sent to the DAC.
 */
enum class PayloadFormat {
    S16_LE,
    S24_3LE,
    /** 24-bit MSB-justified in 32-bit container (UAC2 §2.3.1.6). */
    S24_IN_32,
    /** 24-bit LSB-justified in 32-bit container (non-standard variant). */
    S24_IN_32_LSB,
    S32_LE,
    /** DoP (DSD over PCM): DSD bits in 24-bit PCM frames with marker bytes.
     *  Not a PCM format — DAC extracts DSD from the markers. */
    DOP_24,
    /** Raw DSD bitstream: 1-bit PDM data delivered directly to DSD-capable alt setting.
     *  No PCM framing — raw bitstream to DAC. */
    DSD_RAW,
    /** 16-bit MSB-justified in 3-byte (24-bit) container (UAC2 §2.3.1.7.1; WL-FC2 Case C).
     *  Wire bytes: [0x00, lo, hi] — zero-pad LOW byte, 16-bit sample in positions 1-2.
     *  Admitted under BIT_PERFECT only when sourceBitDepth==16 and DAC alt has subslotSize==3,
     *  bitResolution==24. `gainShiftBits()` returns 8 (lower 8 padding bits cleared after gain). */
    S16_IN_S24_3LE,
    /** 16-bit MSB-justified in 4-byte subslot (UAC2 §2.3.1.7.1; WL-FC2 Case D —
     *  descriptor-bitResolution-agnostic, covers both S24_IN_32-declared and S32_LE-declared
     *  variants since wire bytes are byte-identical: [0x00, 0x00, lo, hi]).
     *  Admitted under BIT_PERFECT only when sourceBitDepth==16 and DAC alt has subslotSize==4,
     *  bitResolution∈{24,32}. `gainShiftBits()` returns 16 (lower 16 padding bits cleared after
     *  gain). `descriptorBitDepth` carries the descriptor's declared value (24 or 32) for
     *  diagnostic surface honesty per diag.Dev1. */
    S16_IN_4BYTE_SUBSLOT,
}
