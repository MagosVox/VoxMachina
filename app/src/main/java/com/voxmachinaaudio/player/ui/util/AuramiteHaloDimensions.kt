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

package com.voxmachinaaudio.player.ui.util

import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Halo bounding-box size for the Memoriae Sacrae cornerstone relic art frame.
 *
 * The `haloSize` field describes the square bounding box around which the
 * [com.voxmachinaaudio.player.ui.components.AuramiteHalo] composable is
 * sized. The art frame sits inside; the radial gradient extends ~1.6× outward
 * via the Canvas draw call in [AuramiteHalo].
 *
 * Mirrors [ReachingHandDimensions] — one companion instance per [VoxScreenClass]
 * bucket. [LargeLandscape] is pre-staged but not currently dispatched by
 * [VoxDimensions.from] (portrait-primary pager; deferred pending landscape work).
 */
public data class AuramiteHaloDimensions(
    /**
     * Square side length in dp of the art frame box the halo surrounds.
     * The relic art [Image] is sized to this value; the halo Canvas expands ~1.6×
     * beyond it via a radial gradient in [com.voxmachinaaudio.player.ui.components.AuramiteHalo].
     */
    val haloSize: Dp,
) {
    public companion object {
        /** Compact bucket (widthDp < 360) — smallest canvas. */
        public val Compact: AuramiteHaloDimensions = AuramiteHaloDimensions(haloSize = 200.dp)

        /** Regular bucket (360–409dp) — baseline phone. */
        public val Regular: AuramiteHaloDimensions = AuramiteHaloDimensions(haloSize = 240.dp)

        /**
         * Large bucket (410dp+) — large flagships / tablet portrait.
         * Portrait-primary; [LargeLandscape] is pre-staged for wide postures.
         */
        public val Large: AuramiteHaloDimensions = AuramiteHaloDimensions(haloSize = 280.dp)

        /**
         * Large-landscape / posture-capped variant. Pre-staged; not currently dispatched
         * by [VoxDimensions.from]. Reserved for landscape posture work.
         */
        public val LargeLandscape: AuramiteHaloDimensions = AuramiteHaloDimensions(haloSize = 300.dp)
    }
}
