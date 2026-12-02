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

package com.voxmachinaaudio.player.common

/** Why a resampler filter mode was kept out for a conversion (neutral across the engine and heretical lanes). */
enum class ResamplerRefusalKind { MEMORY_CEILING, BUILD_FAILED }

/**
 * The last time a resampler filter mode was refused or fell back for a rate pair: the mode refused (the enum NAME, so
 * both lanes' enums share it), why, and the pair it was refused for. A record, not a verdict: whether the listener's
 * picker and the running mode DIVERGE is derived from live state against it (the ViewModel), never latched with it.
 */
data class ResamplerRefusalRecord(
    val refusedModeName: String,
    val kind: ResamplerRefusalKind,
    val sourceRateHz: Int,
    val targetRateHz: Int,
)
