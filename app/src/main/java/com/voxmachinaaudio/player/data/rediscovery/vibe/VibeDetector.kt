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

package com.voxmachinaaudio.player.data.rediscovery.vibe

/**
 * Predicate for whether a chunk signature matches a given vibe.
 *
 * The [matches] function returns a confidence value in [0.0, 1.0]. It is called by
 * [VibeMatcher] during the matching flow against a [VibeChunkSignature] aggregate.
 *
 * VibeDetectors declare coarse boolean-style genre/bpm/key detection. The fine-grained
 * axis scoring (weighted blend with confidence multiplier) is performed by [VibeScoring]
 * separately. VibeDetectors serve as the GATE: if a vibe's detector returns 0.0, the
 * vibe is not a candidate at all; [VibeScoring] refines the score for candidates.
 *
 * In practice most catalog vibes implement this as:
 *   - genre fraction above a threshold (e.g. ≥0.3 jazz tracks)
 *   - BPM centroid in range
 *   - key cluster fraction above a threshold
 *
 * Implementations must be pure and deterministic.
 * No I/O, no state.
 */
public fun interface VibeDetector {
    /**
     * Returns the detection confidence [0.0, 1.0] that [signature] matches this vibe.
     *
     * A return value of 0.0 means the signature is definitively not this vibe.
     * A return value of 1.0 means definitive match. Values in between indicate partial
     * detection confidence.
     *
     * This value feeds into [VibeMatcher]'s candidate selection; [VibeScoring] then
     * computes the full VibeMatchScore for confirmed candidates.
     */
    public fun matches(signature: VibeChunkSignature): Double
}
