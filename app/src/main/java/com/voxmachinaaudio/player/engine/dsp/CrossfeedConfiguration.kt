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

package com.voxmachinaaudio.player.engine.dsp

/**
 * User-facing crossfeed configuration.
 *
 * Settled at session assembly (Law T4) — the [enabled] flag and [preset]
 * are read at session-construction time and decide whether the float
 * pipeline includes a [CrossfeedProcessor]. Crossfeed is on or off; there
 * is no mid-session bypass state.
 *
 * The [preset] is a structural property — changing it triggers
 * `structuralConfigStale` and a session rebuild (or immediate hot-swap
 * via Apply Now with 100 ms rewind).
 *
 * @property enabled Master enable. When false, no [CrossfeedProcessor] is
 *   instantiated — preserves the integer bypass / DSD Native paths. UI-gated
 *   under BIT_PERFECT ("Alteration Forbidden" dialog).
 * @property preset The active BS2B crossfeed preset. Controls filter
 *   frequency and feed level.
 */
data class CrossfeedConfiguration(
    val enabled: Boolean = false,
    val preset: CrossfeedPreset = CrossfeedPreset.MEDIUM,
)

/**
 * Bauer BS2B crossfeed presets.
 *
 * Each preset defines a crossover frequency and a feed level (the level
 * difference between the near and far ear at low frequency, in dB). A larger
 * feed figure is a weaker crossfeed, so [LOW] is the mildest and [HIGH] the
 * strongest.
 *
 * Values from the libbs2b reference implementation's three settings:
 * - [LOW]: 650 Hz, 9.5 dB (Jan Meier)
 * - [MEDIUM]: 700 Hz, 6.0 dB (Chu Moy)
 * - [HIGH]: 700 Hz, 4.5 dB (Bauer, the library's default)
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
