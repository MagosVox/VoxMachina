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

package com.voxmachinaaudio.player.audio

/**
 * Immutable snapshot of UAC2 clock topology for a single device,
 * derived from [DescriptorScanner] parse results.
 *
 * Extracted to a standalone declaration so [ClockTopologyResolver] is
 * testable without any Android types.
 */
internal data class ClockTopology(
    /** terminal entity ID → clock entity ID (from INPUT_TERMINAL / OUTPUT_TERMINAL bCSourceID). */
    val terminalClockLinks: Map<Int, Int>,
    /** Set of clock source entity IDs (CS_AC_CLOCK_SOURCE). */
    val clockSourceIds: Set<Int>,
    /** clock selector entity ID → ordered list of input entity IDs (CS_AC_CLOCK_SELECTOR). */
    val clockSelectorSources: Map<Int, List<Int>>,
    /** clock multiplier entity ID → upstream entity ID (CS_AC_CLOCK_MULTIPLIER). */
    val clockMultiplierSources: Map<Int, Int>,
)
