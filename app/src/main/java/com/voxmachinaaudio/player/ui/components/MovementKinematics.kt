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

/**
 * Pure kinematic helpers for [TheMovement]'s gear-train animation.
 *
 * Extracted from the composable frame loop so that gear math can be
 * unit-tested independently of Compose and the vsync scheduler.
 */


/**
 * Returns the rotation angle (degrees) of a satellite gear meshed to the driver.
 *
 * The satellite counter-rotates (negative) and spins at a rate inversely
 * proportional to its tooth count:
 * `satelliteAngle = -driverAngleDeg × (driverTeeth / satTeeth)`
 *
 * @param driverAngleDeg Current driver rotation in degrees (may be any value).
 * @param driverTeeth    Number of teeth on the driver gear.
 * @param satTeeth       Number of teeth on the satellite gear.
 */
internal fun satelliteAngleDeg(
    driverAngleDeg: Float,
    driverTeeth: Int,
    satTeeth: Int,
): Float = -driverAngleDeg * (driverTeeth.toFloat() / satTeeth)


/**
 * Advances gear velocity by one frame step.
 *
 * When [isPlaying] is true, velocity accelerates toward 1.0 at [accelPerSec]
 * per second. When [isPlaying] is false, velocity decays toward 0.0 at the
 * same rate. Result is coerced to `[0, 1]`.
 *
 * @param current      Current velocity in `[0, 1]`.
 * @param isPlaying    True when the engine session is active and not paused.
 * @param dtSec        Elapsed time since the last frame, in seconds.
 * @param accelPerSec  Acceleration / deceleration rate (velocity units per second).
 */
internal fun stepGearVelocity(
    current: Float,
    isPlaying: Boolean,
    dtSec: Float,
    accelPerSec: Float,
): Float = if (isPlaying) {
    (current + accelPerSec * dtSec).coerceAtMost(1f)
} else {
    (current - accelPerSec * dtSec).coerceAtLeast(0f)
}
