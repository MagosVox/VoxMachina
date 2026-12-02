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

package com.voxmachinaaudio.player.engine.regime

/**
 * The declared principle that determined regime selection.
 *
 * Audit trail — any selection can be traced to its governing principle.
 * Reported in diagnostics and trial reports.
 *
 * Charter Laws:
 * - I.1 (Build for truth): principle is named, not implied.
 *   Every selection declares which dimension was decisive.
 *   No consumer infers the governing principle from raw fields.
 * - D3 (Enum types for classified states): principle is enum, never string.
 * - I.7 (Diagnostics are part of the design): principle flows through
 *   [RegimeSelectionSnapshot] into the diagnostic surface.
 */
enum class RegimeSelectionPrinciple {
    /** Winner had highest bitResolution among candidates. */
    HIGHEST_SIGNAL_QUALITY,

    /** Equal bitResolution; winner had smallest subslotSize (bandwidth efficiency). */
    BANDWIDTH_EFFICIENCY,

    /** All higher-priority dimensions equal; winner resolved by alternateSetting tiebreak. */
    DETERMINISTIC_TIEBREAK,

    /** Single admissible candidate — no ranking needed. */
    ONLY_CANDIDATE,

    /** BIT_PERFECT/SOURCE_MATCHING exact match. */
    EXACT_SOURCE_MATCH,

    /** DSD source routed via [DsdRegimeRouter] cascade.
     *  Not ranked — cascade order (Native > DoP > PCM) is fixed policy. */
    DSD_ROUTED,
}
