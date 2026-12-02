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

// MIRROR: copied from audio/transform/ResamplerFilterMode.kt per charter.H1.
// Diff on DSP/transport changes.
package com.voxmachinaaudio.player.heretical.transform

/**
 * User-selectable resampling filter mode (Iron Furnace).
 *
 * The four modes are four designs of ONE cascade: a single FFT overlap-save lowpass
 * stage, a short polyphase stage for the exact rational ratio, and halfbands for the octave steps. MATHEMATICAL and
 * BRICKWALL are its linear-phase form; MINIMUM_PHASE and APODIZING are the minimum-phase transforms of the same stages.
 *
 * The description is a mode-qualified claim and states only what the mode is HELD to by the Engine's measurement
 * against libsoxr VHQ; every figure a session actually runs at (taps, stage rates, group
 * delay, passband edge) is read from the built resampler's description, never from this enum.
 *
 * [nativeValue] mirrors the C++ ResamplerMode enum (resampler_cascade.h kMode*).
 */
enum class ResamplerFilterMode(
    val nativeValue: Int,
    val label: String,
    val description: String,
) {
    /** Linear phase. Held to parity or better with libsoxr VHQ on the measures it is held to; no held cell is carried. Default. */
    MATHEMATICAL(0, "Mathematical",
        "Linear phase · cascade"),

    /** The minimum-phase transform of the same stages. Held to stopband, images, alias and distortion. */
    MINIMUM_PHASE(1, "Minimum Phase",
        "Minimum phase · the same stages · ringing follows the transient"),

    /** Minimum phase with a relaxed passband edge. Held to the same four measures as MINIMUM_PHASE. */
    APODIZING(2, "Apodizing",
        "Minimum phase · relaxed passband edge"),

    /** Linear phase with the sharper passband edge. Held as MATHEMATICAL is held. */
    BRICKWALL(3, "Brickwall",
        "Linear phase · cascade · sharper passband edge"),
}
