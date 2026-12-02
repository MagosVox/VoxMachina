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
 * Sigil and touch-zone geometry for the Reaching Hand Threshold Page (Sanctum page VII).
 *
 * Bucketed by [VoxScreenClass] as populated by [VoxDimensions.from]. [VoxScreenClass] has
 * three values (Compact / Regular / Large), each dispatched by the factory `when`. The
 * companion constant [ReachingHandDimensions.LargeLandscape] is a pre-staged entry for
 * wide-layout postures and is NOT currently dispatched by the factory — it is intentionally
 * deferred pending landscape posture work.
 *
 * Geometric floor proof:
 *   Chord between adjacent clock-face positions (every 30°) = 2r·sin(15°) ≈ 0.518r.
 *   At the Compact floor (r = 140dp): chord ≈ 72.5dp, which is > 56dp touch zone
 *   (Material 48dp floor + 8dp isolation) — adjacent zones do not collide.
 *   Non-collision survives the runtime sigil clamp (see ChapterThresholdPage): on a
 *   narrow 320dp Compact the effective r drops to ~132dp, chord ≈ 68.3dp, still > 56dp.
 *
 * Runtime sigil clamp — Regular-class note for hardware-tuning sessions:
 *   ChapterThresholdPage clamps effectiveSigil = min(sigilSize, maxWidth − touchZoneSize).
 *   On a typical 390dp Regular phone: min(360dp, 390dp − 64dp) = min(360dp, 326dp) = 326dp.
 *   The clamp fires on Regular whenever maxWidth < sigilSize + touchZoneSize
 *   (360 + 64 = 424dp). Any Regular device narrower than 424dp delivers a ~326dp sigil,
 *   not the raw 360dp spec. This is correct corrective behaviour — zones remain on-screen.
 *   Hardware-tuning sessions should expect the clamped size on common Regular hardware
 *   (e.g. Pixel 7 at 392dp, Galaxy S24 at 384dp) rather than the raw 360dp constant.
 *
 * Tablet cap: 480dp keeps the sigil from consuming the tablet canvas; the chamber
 * feels inhabited, not wallpapered.
 *
 * Large-landscape entry (480dp) corresponds to the posture-capped wide-screen case.
 * Large portrait and large landscape both resolve
 * from [VoxScreenClass.Large] — the pager layout is portrait-primary; the 480dp entry
 * is the ceremonial cap for wide-layout postures at the Large bucket.
 */
public data class ReachingHandDimensions(
    /**
     * Diameter of the centered sigil square in dp.
     * Source asset is `R.drawable.splash_logo_black` (~1600×1600px, gold-on-matte-black JPG).
     */
    val sigilSize: Dp,

    /**
     * Diameter of each of the twelve invisible touch zones in dp.
     * Touch zones are centered at clock-face positions on the sigil bounding box.
     */
    val touchZoneSize: Dp,
) {
    public companion object {
        /** Compact bucket (widthDp < 360): phone portrait — smallest canvas. */
        public val Compact: ReachingHandDimensions = ReachingHandDimensions(
            sigilSize     = 280.dp,
            touchZoneSize = 56.dp,
        )

        /** Regular bucket (360–409dp): baseline phone — Pixel 7 / S24 etc. */
        public val Regular: ReachingHandDimensions = ReachingHandDimensions(
            sigilSize     = 360.dp,
            touchZoneSize = 64.dp,
        )

        /**
         * Large bucket (410dp+): large flagships / tablet portrait.
         * The pager is portrait-primary; on wide-layout postures use [LargeLandscape].
         */
        public val Large: ReachingHandDimensions = ReachingHandDimensions(
            sigilSize     = 440.dp,
            touchZoneSize = 72.dp,
        )

        /**
         * Large-landscape / posture-capped: ceremonial 480dp cap keeps the sigil
         * from consuming the tablet canvas on the widest Large-class postures.
         */
        public val LargeLandscape: ReachingHandDimensions = ReachingHandDimensions(
            sigilSize     = 480.dp,
            touchZoneSize = 72.dp,
        )
    }
}
