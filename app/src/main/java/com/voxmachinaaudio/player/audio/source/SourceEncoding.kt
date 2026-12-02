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

package com.voxmachinaaudio.player.audio.source

/**
 * Encoding domain of the source — distinguishes PCM from DSD at the type level.
 *
 * Used by the regime classifier to route DSD sources to the correct pipeline
 * domain (Native DSD, DoP, or DSD→PCM decimation) instead of the PCM path.
 *
 * Charter Law A1: source truth explicit.
 */
enum class SourceEncoding {
    /** Linear PCM — standard sample-based audio. All existing sources. */
    PCM,
    /** DSD (Direct Stream Digital) — 1-bit delta-sigma modulation. */
    DSD,
}
