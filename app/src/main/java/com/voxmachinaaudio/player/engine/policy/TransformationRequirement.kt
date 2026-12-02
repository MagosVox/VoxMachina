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

package com.voxmachinaaudio.player.engine.policy

/**
 * Named transformations that would be needed to make an inadmissible
 * source admissible to the current session path.
 *
 * [PCM_ENCODING_UNSUPPORTED] and [CHANNEL_LAYOUT_UNSUPPORTED] name
 * failure modes rather than feasible transformations. They exist so the
 * result model can carry them as explicit named barriers, even though
 * no transformation pipeline can resolve them today.
 *
 * ## Phase classification
 *
 * Each requirement declares a [phase] that governs execution order
 * in [com.voxmachinaaudio.player.audio.transform.TransformationFactory].
 * Channel-shape transforms (phase 0) execute before rate-shape transforms
 * (phase 1), which execute before the modulation transform (phase 2). This is law, not convention — correct behavior must not
 * depend on caller list ordering or enum ordinal. New transforms must
 * declare their phase on introduction.
 *
 * Doctrine anchor: charter.C3
 */
enum class TransformationRequirement(val label: String, val phase: Int) {
    /** Phase 0: channel-shape. */
    DUPLICATE_MONO_TO_STEREO("Duplicate mono to stereo", phase = 0),
    /** Phase 0: channel-shape. */
    DOWNMIX_TO_STEREO("Downmix multichannel to stereo", phase = 0),
    /** Phase 0: channel-shape. Wide on a DAC with no stereo alternate: stereo folded to the one mono wire channel. */
    FOLD_TO_MONO("Fold to mono", phase = 0),
    /** Phase 1: rate-shape. */
    RESAMPLE("Resample to target rate", phase = 1),
    /**
     * Phase 2: modulation. The delta-sigma modulator that renders a
     * float PCM source as native DSD under the `MODULATED_DSD` policy runs AFTER every channel-
     * and rate-shape transform: it consumes the stereo, family-matched, headroom-trimmed float
     * stream and is the last transform before the DSD wire. Its phase is declared on introduction (charter C3). The factory has no builder for it - the modulating
     * reader is a SOURCE, built by the session family, so [TransformationFactory] rejects it
     * as not yet implemented, truthfully.
     */
    PCM_TO_DSD_MODULATION("Modulate PCM to native DSD", phase = 2),
    /** Unresolvable barrier — no feasible transformation. */
    PCM_ENCODING_UNSUPPORTED("PCM encoding cannot be normalized to float32", phase = Int.MAX_VALUE),
    /** Unresolvable barrier — no feasible transformation. */
    CHANNEL_LAYOUT_UNSUPPORTED("Channel layout is not simple interleaved", phase = Int.MAX_VALUE),
}
