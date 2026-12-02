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

// MIRROR: copied from engine/dsp/ConvolverConfiguration.kt per charter.H1.
// Diff on DSP/transport changes.
package com.voxmachinaaudio.player.heretical.dsp

/**
 * Heretical copy of engine/dsp/ConvolverConfiguration.kt — DSP logic byte-faithful. See the
 * origin for architecture rationale.
 *
 * User-facing convolver configuration.
 *
 * @property enabled Master enable. When false, no [ConvolverProcessor] is instantiated.
 * @property activeIrUri Persistent SAF URI string of the loaded IR. Null when no IR loaded.
 * @property activeIrDisplayName Human-readable label. Null when no IR is loaded.
 */
data class ConvolverConfiguration(
    val enabled: Boolean = false,
    val activeIrUri: String? = null,
    val activeIrDisplayName: String? = null,
) {
    /**
     * True when the convolver should NOT be in the float pipeline.
     */
    fun isInactive(): Boolean = !enabled || activeIrUri == null
}
