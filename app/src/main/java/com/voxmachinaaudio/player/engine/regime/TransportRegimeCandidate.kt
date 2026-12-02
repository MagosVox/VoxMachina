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

import com.voxmachinaaudio.player.audio.DescriptorProfile
import com.voxmachinaaudio.player.audio.PayloadFormat

/**
 * An admitted candidate for regime ranking.
 *
 * Wraps [DescriptorProfile] (full transport context) + inferred [PayloadFormat].
 * Produced by admission filtering, consumed by ranking.
 *
 * Charter Laws:
 * - B1 (Admission explicit): only admitted candidates become [TransportRegimeCandidate].
 *   Existence in this type means "passed all admission stages."
 * - Dev1 (Scanner truth only): [profile] traces to real descriptor bytes.
 * - I.1 (Build for truth): [payloadFormat] inferred mechanically from
 *   subslotSize + bitResolution — no guessing, no fallback.
 */
data class TransportRegimeCandidate(
    val profile: DescriptorProfile,
    val payloadFormat: PayloadFormat,
)
