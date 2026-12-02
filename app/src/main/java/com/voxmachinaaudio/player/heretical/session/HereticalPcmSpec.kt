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

// Zero engine.* or audio.* imports (charter.H1).
package com.voxmachinaaudio.player.heretical.session

/**
 * Integer PCM format specification for heretical-side sink packing.
 *
 * AAudio-relevant slimmed-down variant of the engine's `audio/StreamSpec.kt` +
 * `audio/PayloadFormat.kt`. USB-DAC-specific fields (endpoint addresses, sync type,
 * max packet size, USB speed class) and DSD/DoP variants are excluded — they are
 * irrelevant to the AudioFlinger / AAudio transport.
 *
 * Enum values declared so [SinkSelector] and [NarrowingPlan] compile; [HereticalPcmPacker] consumes them.
 *
 * Zero [engine.*] / [audio.*] imports (charter.H1).
 */
internal enum class HereticalPcmSpec {

    /**
     * 16-bit little-endian signed PCM. 2 bytes per sample, 4 bytes per stereo frame.
     * The broadest integer-EXCLUSIVE format on consumer Android HALs.
     */
    S16_LE,

    /**
     * 24-bit packed in a 32-bit container (MSB-justified). 4 bytes per sample,
     * 8 bytes per stereo frame. "24-in-32" — same wire shape as the engine's S24_IN_32
     * payload format, without UAC subslot semantics.
     */
    S24In32,

    /**
     * 24-bit packed (3 bytes per sample, little-endian). 3 bytes per sample,
     * 6 bytes per stereo frame. Less common in AAudio EXCLUSIVE HALs.
     */
    S24_3LE,

    /**
     * 32-bit signed PCM. 4 bytes per sample, 8 bytes per stereo frame. Highest precision;
     * common on Pixel built-in speaker and flagship DAC HALs when ENCODING_PCM_32BIT is
     * supported in EXCLUSIVE mode.
     */
    S32_LE,
}
