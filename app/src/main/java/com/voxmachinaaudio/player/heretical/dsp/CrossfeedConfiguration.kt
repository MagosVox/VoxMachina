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

// MIRROR: copied from engine/dsp/CrossfeedConfiguration.kt per charter.H1.
// Diff on DSP/transport changes.
package com.voxmachinaaudio.player.heretical.dsp

/**
 * Heretical copy of engine/dsp/CrossfeedConfiguration.kt — DSP logic byte-faithful. See the
 * origin for architecture rationale.
 *
 * User-facing crossfeed configuration.
 *
 * @property enabled Master enable. When false, no [CrossfeedProcessor] is instantiated.
 * @property preset The active BS2B crossfeed preset. Controls filter frequency and feed level.
 */
data class CrossfeedConfiguration(
    val enabled: Boolean = false,
    val preset: CrossfeedPreset = CrossfeedPreset.MEDIUM,
)

/**
 * Bauer BS2B crossfeed presets. A larger feed figure is a weaker crossfeed, so [LOW] is the
 * mildest and [HIGH] the strongest.
 *
 * @property frequencyHz Crossover frequency in Hz.
 * @property feedLevelDb Bass level difference in dB between the near and far ear (direct minus
 *   crossfed at low frequency); a larger figure is a weaker crossfeed.
 * @property label User-facing label for the DSP screen radio selector.
 */
enum class CrossfeedPreset(
    val frequencyHz: Int,
    val feedLevelDb: Float,
    val label: String,
) {
    LOW(650, 9.5f, "Subtle"),
    MEDIUM(700, 6.0f, "Natural"),
    HIGH(700, 4.5f, "Strong"),
}
