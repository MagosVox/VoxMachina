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

package com.voxmachinaaudio.player.ui.screens

/**
 * Per-alt continuous-range display token. Empty string when the alt is discrete-only.
 * VISUAL PLACEHOLDER — format (separator, abbreviation) is provisional. Kept pure (no Compose/Android) for FR-1 unit test.
 */
internal fun continuousRangeLabel(range: IntRange?): String =
    if (range == null) "" else " · cont ${range.first / 1000}–${range.last / 1000}k"

/**
 * Full per-alt rates-row label: discrete rates in kHz joined by "/", with the
 * continuous-range token appended (empty for discrete-only alts).
 *
 * Falls back to "—" when the alt advertises NO discrete rates — e.g. a sub-44100-only
 * continuous range whose canonical projection ([sampleRates]) is empty. Without the
 * `.ifEmpty` guard the row would render as a blank (or a bare leading-space token),
 * because `joinToString` on an empty set yields "" (not null).
 * Pure (no Compose/Android) for FR-1 unit test.
 */
internal fun altRatesLabel(sampleRates: Set<Int>, continuousRange: IntRange?): String =
    sampleRates.sorted().joinToString("/") { "${it / 1000}k" }.ifEmpty { "—" } +
        continuousRangeLabel(continuousRange)
