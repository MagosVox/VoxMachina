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

import com.voxmachinaaudio.player.engine.regime.RegimeSelectionSnapshot

/**
 * Pure, JVM-testable display-logic helpers for `AdvancedDiagnosticsScreen.kt`.
 *
 * Extracted so the two truth-fixes on the fidelity diagnostics panel are unit-testable without a
 * Compose harness. No Compose/Android dependency beyond the plain data types.
 */

/**
 * Label for the "Regime" diagnostics line.
 *
 * Distinguishes "not classified" (no [RegimeSelectionSnapshot] present — idle,
 * pre-scan, or post-detach; nothing was ever submitted for admission) from a
 * genuine rejection (a device was bound and admission ran, but [RegimeSelectionSnapshot.selected]
 * came back false). Mirrors the null-to-"—" idiom every sibling REGIME line already
 * uses (`AdvancedDiagnosticsScreen.kt:211-216`).
 *
 * @param regimeSelection The session's regime selection snapshot, or null when no
 * device is bound / nothing has been classified yet.
 * @return `"—"` when null, `"Selected"` when a regime was chosen, `"Rejected"` when
 * a genuine rejection occurred.
 */
internal fun regimeLabel(regimeSelection: RegimeSelectionSnapshot?): String = when {
    regimeSelection == null -> "—"
    regimeSelection.selected -> "Selected"
    else -> "Rejected"
}

/**
 * Formats a raw sample rate in Hz as a human-readable kHz string.
 *
 * Integer multiples of 1000 Hz render without a decimal (e.g. `48000 → "48 kHz"`).
 * Non-integer-kHz rates render to one decimal place (e.g. `44100 → "44.1 kHz"`).
 *
 * Shared convention with `annexFormatRateHz` (`AnnexDsdRateLogic.kt`) and the
 * inline formatting at `NowPlayingScreen.kt:6429-6430`.
 *
 * @param hz Raw sample rate in Hz.
 * @return Formatted kHz label.
 */
internal fun formatRateKHz(hz: Int): String = when {
    hz % 1000 == 0 -> "${hz / 1000} kHz"
    else -> "${"%.1f".format(hz / 1000.0)} kHz"
}
