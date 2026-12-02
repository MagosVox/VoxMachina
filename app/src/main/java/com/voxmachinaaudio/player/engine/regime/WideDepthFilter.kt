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
 * Pure, testable pre-filter for the Wide output depth.
 *
 * The Wide target's depth axis constrains which alternate the [RegimeRanker] receives. It operates as a
 * **pre-filter applied immediately before [RegimeRanker.rank]** on the admitted [TransportRegimeCandidate]
 * set - candidates are narrowed to those whose `profile.bitResolution` matches [wideDepthBits]; the
 * empty-set case produces an honest refusal with [TrackRejectionReason.WIDE_OUTPUT_TARGET_CONFLICT]
 * (charter VI.1).
 *
 * The filter is applied only when [wideDepthBits] is non-null - the classifier passes the Wide target's
 * depth, and only under Wide, so every other policy and Wide Auto depth return the candidate list
 * **unchanged**: no filtering, no side-effects, no reordering.
 *
 * **Pure Kotlin. No Android dependencies. JVM-testable.**
 */
internal fun filterCandidatesByWideDepth(
    candidates: List<TransportRegimeCandidate>,
    wideDepthBits: Int?,
): List<TransportRegimeCandidate> =
    if (wideDepthBits != null) {
        candidates.filter { it.profile.bitResolution == wideDepthBits }
    } else {
        candidates
    }
