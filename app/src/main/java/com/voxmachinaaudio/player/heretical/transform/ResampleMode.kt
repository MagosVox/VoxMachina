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

// MIRROR: copied from audio/transform/ResampleMode.kt per charter.H1.
// Diff on DSP/transport changes.
package com.voxmachinaaudio.player.heretical.transform

/**
 * Resampler algorithm mode. There is one: the native cascade (the Kotlin LINEAR, NEAREST and polyphase twins were
 * production-unreachable and are retired). The figures a session runs at are read from the
 * built resampler's description (ResamplerConfiguration), never from this label.
 */
enum class ResampleMode(val label: String) {
    /** The resampler-owned cascade (halfbands, a short polyphase stage, an FFT lowpass), by exact rational ratio. */
    POLYPHASE_WINDOWED_SINC("Resampler cascade"),
}
