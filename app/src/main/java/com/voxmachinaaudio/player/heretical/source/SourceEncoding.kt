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

// MIRROR: copied from audio/source/SourceEncoding.kt per charter.H1.
// Diff on DSP/transport changes.
package com.voxmachinaaudio.player.heretical.source

/**
 * Encoding domain of the source — distinguishes PCM from DSD at the type level.
 *
 * Used by the heretical pipeline to route DSD sources to the DSD→PCM decimation
 * path exclusively (never DoP or Native DSD — those are USB-transport-only).
 *
 * Charter Law A1: source truth explicit.
 */
enum class SourceEncoding {
    /** Linear PCM — standard sample-based audio. All existing sources. */
    PCM,
    /** DSD (Direct Stream Digital) — 1-bit delta-sigma modulation. Heretical: decimated to PCM only. */
    DSD,
}
