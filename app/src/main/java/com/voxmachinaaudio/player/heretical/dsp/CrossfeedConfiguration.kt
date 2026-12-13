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
 * Settled at session assembly (Law T4) — the [enabled] flag, the [preset] and
 * the [custom] voicing are read at session-construction time and decide whether
 * the float pipeline includes a [CrossfeedProcessor] and which voicing it runs.
 * Crossfeed is on or off; there is no mid-session bypass state.
 *
 * The [preset] and the [custom] voicing are structural properties — changing
 * either triggers `structuralConfigStale` and a session rebuild (or immediate
 * hot-swap via Apply Now with 100 ms rewind).
 *
 * @property enabled Master enable. When false, no [CrossfeedProcessor] is
 *   instantiated — preserves the integer bypass / DSD Native paths. UI-gated
 *   under BIT_PERFECT ("Alteration Forbidden" dialog).
 * @property preset The active crossfeed choice: one of three named presets, or
 *   [CrossfeedPreset.CUSTOM].
 * @property custom The listener's own voicing. It is run only while [preset] is
 *   [CrossfeedPreset.CUSTOM], and is kept while a named preset is chosen. It has
 *   no default: every site that builds a configuration supplies it.
 */
data class CrossfeedConfiguration(
    val enabled: Boolean = false,
    val preset: CrossfeedPreset = CrossfeedPreset.MEDIUM,
    val custom: CrossfeedVoicing,
)

/**
 * One crossfeed voicing: the cut frequency in Hz and the feed level in tenths of
 * a decibel (the reference's own units). The feed level is the bass level
 * difference between the near and far ear; a larger figure is a weaker
 * crossfeed.
 *
 * It can be made only through [of], which bounds both numbers to
 * [MIN_CUT_HZ]..[MAX_CUT_HZ] and [MIN_LEVEL_TENTHS_DB]..[MAX_LEVEL_TENTHS_DB].
 * It has no public constructor and no `copy`, so every instance is in range and
 * no site checks.
 *
 * @property cutHz Cut frequency in Hz.
 * @property levelTenthsDb Feed level in tenths of a decibel.
 */
class CrossfeedVoicing private constructor(
    val cutHz: Int,
    val levelTenthsDb: Int,
) {
    override fun equals(other: Any?): Boolean =
        other is CrossfeedVoicing && cutHz == other.cutHz && levelTenthsDb == other.levelTenthsDb

    override fun hashCode(): Int = 31 * cutHz + levelTenthsDb

    override fun toString(): String = "CrossfeedVoicing(cutHz=$cutHz, levelTenthsDb=$levelTenthsDb)"

    companion object {
        const val MIN_CUT_HZ = 300
        const val MAX_CUT_HZ = 2000
        const val MIN_LEVEL_TENTHS_DB = 10
        const val MAX_LEVEL_TENTHS_DB = 150

        /** The one factory: bounds both numbers into range. */
        fun of(cutHz: Int, levelTenthsDb: Int): CrossfeedVoicing =
            CrossfeedVoicing(
                cutHz.coerceIn(MIN_CUT_HZ, MAX_CUT_HZ),
                levelTenthsDb.coerceIn(MIN_LEVEL_TENTHS_DB, MAX_LEVEL_TENTHS_DB),
            )
    }
}

/**
 * Crossfeed choices: three named presets and a custom voicing.
 *
 * A larger feed figure is a weaker crossfeed, so [LOW] is the mildest of the
 * three and [HIGH] the strongest.
 *
 * Values from the libbs2b reference implementation's three settings:
 * - [LOW]: 650 Hz, 9.5 dB (Jan Meier)
 * - [MEDIUM]: 700 Hz, 6.0 dB (Chu Moy)
 * - [HIGH]: 700 Hz, 4.5 dB (Bauer, the library's default)
 *
 * @property voicing The preset's own voicing; null for [CUSTOM], whose voicing
 *   is the one carried in [CrossfeedConfiguration.custom].
 * @property label User-facing label for the DSP screen radio selector.
 */
enum class CrossfeedPreset(
    val voicing: CrossfeedVoicing?,
    val label: String,
) {
    LOW(CrossfeedVoicing.of(650, 95), "Subtle"),
    MEDIUM(CrossfeedVoicing.of(700, 60), "Natural"),
    HIGH(CrossfeedVoicing.of(700, 45), "Strong"),
    CUSTOM(null, "Custom"),
    ;

    companion object {
        /** What Custom reads as until the listener sets it: Natural's voicing. */
        val DEFAULT_CUSTOM: CrossfeedVoicing = checkNotNull(MEDIUM.voicing)
    }
}

/**
 * The label a crossfeed choice carries on the pipeline card: a named preset
 * gives its label; [CrossfeedPreset.CUSTOM] gives "Custom" and its two numbers,
 * whatever they are.
 */
fun crossfeedLabel(preset: CrossfeedPreset, custom: CrossfeedVoicing): String =
    if (preset == CrossfeedPreset.CUSTOM) {
        val tenths = custom.levelTenthsDb
        "Custom, ${custom.cutHz} Hz, ${tenths / 10}.${tenths % 10} dB"
    } else {
        preset.label
    }
