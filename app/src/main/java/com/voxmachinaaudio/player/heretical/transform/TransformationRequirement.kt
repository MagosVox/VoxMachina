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

// MIRROR: copied from engine/policy/TransformationRequirement.kt per charter.H1.
// Diff on DSP/transport changes.
// HERETICAL DELTA: package is heretical.transform (pure-data copy; no USB deps).
package com.voxmachinaaudio.player.heretical.transform

/**
 * Named transformations that would be needed to make an inadmissible
 * source admissible to the current session path.
 *
 * This enum names the requirements; it does not implement them.
 *
 * [PCM_ENCODING_UNSUPPORTED] and [CHANNEL_LAYOUT_UNSUPPORTED] name
 * failure modes rather than feasible transformations.
 *
 * ## Phase classification
 *
 * Each requirement declares a [phase] that governs execution order.
 * Channel-shape transforms (phase 0) execute before rate-shape transforms
 * (phase 1). This is law, not convention.
 *
 * Doctrine anchor: charter.C3
 */
enum class TransformationRequirement(val label: String, val phase: Int) {
    /** Phase 0: channel-shape. */
    DUPLICATE_MONO_TO_STEREO("Duplicate mono to stereo", phase = 0),
    /** Phase 0: channel-shape. */
    DOWNMIX_TO_STEREO("Downmix multichannel to stereo", phase = 0),
    /** Phase 1: rate-shape. */
    RESAMPLE("Resample to target rate", phase = 1),
    /** Unresolvable barrier — no feasible transformation. */
    PCM_ENCODING_UNSUPPORTED("PCM encoding cannot be normalized to float32", phase = Int.MAX_VALUE),
    /** Unresolvable barrier — no feasible transformation. */
    CHANNEL_LAYOUT_UNSUPPORTED("Channel layout is not simple interleaved", phase = Int.MAX_VALUE),
}
