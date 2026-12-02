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

package com.voxmachinaaudio.player.ui.components

import kotlin.random.Random

/**
 * The stage's seek gestures (a seek moves the Emblem's rings with the player cog's own gestures; the Filament and
 * Cog's near cog moves the same way), the cog's VALUES run on the stage's OWN frame clock (the stage uses the frame clock only; none of the cog's `delay` loops):
 *
 *  - **The whip** (a tap-seek, or a restart of the track, which is a seek back to zero): 180 degrees in the seek
 *    direction with a quadratic ease-out over 12 steps of 16 ms (192 ms), plus a burst of 3..5 sparks at its start. A
 *    re-trigger mid-whip abandons the rest of the first, as the cog's does.
 *  - **The scrub** (a seekbar drag): a jerky turn of `dir * (4 +/- 1.5)` degrees per 32 ms of drag, and a burst of 2..4
 *    sparks about every 200 ms, the first at the first jerk; direction 0 turns and sparks nothing.
 *
 * Each ring follows its OWN turning sense (the band turns against the outer ring and the full-scale ring), as the surge
 * does: the delta is applied through [TurningKinematics.nudgeRings]. The surge stays the track change's alone; nothing
 * here touches it.
 */
internal class LuminousGestures(private val rng: Random = Random.Default) {
    private var prevTapCount = 0
    private var seen = false
    private var whipDir = 0f
    private var whipT = -1f
    private var whipEased = 0f
    private var scrubAccum = 0f
    private var sparkAge = SPARK_PERIOD_S

    fun reset() {
        seen = false
        whipT = -1f
        scrubAccum = 0f
        sparkAge = SPARK_PERIOD_S
    }

    /**
     * @param tapSeekCount increments on every tap-seek (the screen's event); [tapSeekDir] its direction (+1 or -1).
     * @param restart [SurgeMarkers.restart]: a skip back restarted the track (a whip backward).
     */
    @Suppress("LongParameterList")
    fun <G : StageGeometry> step(
        dt: Float,
        tapSeekCount: Int,
        tapSeekDir: Float,
        restart: Boolean,
        scrubbing: Boolean,
        scrubDir: Float,
        kin: TurningKinematics,
        thrower: StageSparkThrower<G>,
        g: G,
    ) {
        if (seen) {
            if (tapSeekCount != prevTapCount && tapSeekDir != 0f) startWhip(tapSeekDir, kin, thrower, g)
            if (restart) startWhip(-1f, kin, thrower, g)
        }
        prevTapCount = tapSeekCount
        seen = true

        if (whipT >= 0f) {
            whipT += dt
            val t = minOf(1f, whipT / WHIP_S)
            val eased = 1f - (1f - t) * (1f - t)   // quadratic ease-out
            kin.nudgeRings(180f * whipDir * (eased - whipEased))
            whipEased = eased
            if (t >= 1f) whipT = -1f
        }

        if (scrubbing && scrubDir != 0f) {
            scrubAccum += dt
            while (scrubAccum >= JERK_PERIOD_S) {
                scrubAccum -= JERK_PERIOD_S
                kin.nudgeRings(scrubDir * (JERK_DEG + (rng.nextDouble().toFloat() - 0.5f) * 3f))
            }
            sparkAge += dt
            if (sparkAge > SPARK_PERIOD_S) {
                sparkAge = 0f
                thrower.burst((2..4).random(rng), scrubDir, g, kin.sparks)   // fewer than a whip
            }
        } else {
            scrubAccum = 0f
            sparkAge = SPARK_PERIOD_S   // the next scrub's first jerk bursts at once
        }
    }

    private fun <G : StageGeometry> startWhip(dir: Float, kin: TurningKinematics, thrower: StageSparkThrower<G>, g: G) {
        whipDir = if (dir < 0f) -1f else 1f
        whipT = 0f
        whipEased = 0f
        thrower.burst((3..5).random(rng), whipDir, g, kin.sparks)
    }

    companion object {
        /** The cog's whip: 12 steps of 16 ms. */
        const val WHIP_S = 0.192f

        /** The cog's scrub: one jerk per 32 ms, 4 degrees base. */
        const val JERK_PERIOD_S = 0.032f
        const val JERK_DEG = 4f

        /** The cog's scrub spark cadence. */
        const val SPARK_PERIOD_S = 0.2f
    }
}
