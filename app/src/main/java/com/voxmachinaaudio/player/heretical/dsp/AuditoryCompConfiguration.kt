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

// MIRROR: copied from engine/dsp/AuditoryCompConfiguration.kt per charter.H1.
// Diff on DSP/transport changes.
package com.voxmachinaaudio.player.heretical.dsp

/**
 * Heretical copy of engine/dsp/AuditoryCompConfiguration.kt — DSP logic byte-faithful. See the
 * origin for architecture rationale.
 *
 * User-facing auditory compensation configuration.
 *
 * @property enabled Master enable. When false, no [AuditoryCompProcessor] is instantiated.
 * @property referenceLevelDb The user's reference listening level in dB SPL. Range: typically 50–80.
 */
data class AuditoryCompConfiguration(
    val enabled: Boolean = false,
    val referenceLevelDb: Float = 75f,
)
