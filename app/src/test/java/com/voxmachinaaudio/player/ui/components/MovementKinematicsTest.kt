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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM unit tests for the pure gear-kinematic helpers in [MovementKinematics].
 *
 * Rite of the Artificer's Annex — Gate A, Logis [P0] proof artifact.
 *
 * Covers:
 * - [satelliteAngleDeg]: opposite-direction counter-rotation + inverse-ratio speed.
 * - [stepGearVelocity]: accelerates toward 1 when playing, decays toward 0 when
 *   paused, and stays in `[0, 1]` at extremes.
 */
class MovementKinematicsTest {

    private val FLOAT_DELTA = 1e-5f

    // ── satelliteAngleDeg ──────────────────────────────────────────────────────

    @Test
    fun `satelliteAngleDeg counter-rotates — positive driver gives negative satellite`() {
        val sat = satelliteAngleDeg(driverAngleDeg = 90f, driverTeeth = 12, satTeeth = 12)
        assertTrue("Expected negative satellite angle, got $sat", sat < 0f)
    }

    @Test
    fun `satelliteAngleDeg with equal teeth is exactly negative driver angle`() {
        val sat = satelliteAngleDeg(driverAngleDeg = 45f, driverTeeth = 12, satTeeth = 12)
        assertEquals(-45f, sat, FLOAT_DELTA)
    }

    @Test
    fun `satelliteAngleDeg smaller satellite spins faster — 12 driver to 8 sat`() {
        // 12 driver / 8 sat → ratio = 1.5 → satellite rotates 1.5× faster.
        val sat = satelliteAngleDeg(driverAngleDeg = 120f, driverTeeth = 12, satTeeth = 8)
        assertEquals(-180f, sat, FLOAT_DELTA)
    }

    @Test
    fun `satelliteAngleDeg larger satellite spins slower — 12 driver to 18 sat`() {
        // 12 driver / 18 sat → ratio = 0.666… → satellite rotates slower.
        val sat = satelliteAngleDeg(driverAngleDeg = 180f, driverTeeth = 12, satTeeth = 18)
        assertEquals(-120f, sat, FLOAT_DELTA)
    }

    @Test
    fun `satelliteAngleDeg zero driver angle gives zero satellite angle`() {
        val sat = satelliteAngleDeg(driverAngleDeg = 0f, driverTeeth = 12, satTeeth = 8)
        assertEquals(0f, sat, FLOAT_DELTA)
    }

    // ── stepGearVelocity ───────────────────────────────────────────────────────

    @Test
    fun `stepGearVelocity accelerates toward 1 when playing`() {
        val result = stepGearVelocity(
            current = 0f,
            isPlaying = true,
            dtSec = 0.1f,
            accelPerSec = 2f,
        )
        // 0 + 2 * 0.1 = 0.2
        assertEquals(0.2f, result, FLOAT_DELTA)
    }

    @Test
    fun `stepGearVelocity decays toward 0 when paused`() {
        val result = stepGearVelocity(
            current = 1f,
            isPlaying = false,
            dtSec = 0.1f,
            accelPerSec = 2f,
        )
        // 1 - 2 * 0.1 = 0.8
        assertEquals(0.8f, result, FLOAT_DELTA)
    }

    @Test
    fun `stepGearVelocity does not exceed 1 when playing at full velocity`() {
        val result = stepGearVelocity(
            current = 1f,
            isPlaying = true,
            dtSec = 1f,
            accelPerSec = 2f,
        )
        assertEquals(1f, result, FLOAT_DELTA)
    }

    @Test
    fun `stepGearVelocity does not go below 0 when paused at zero velocity`() {
        val result = stepGearVelocity(
            current = 0f,
            isPlaying = false,
            dtSec = 1f,
            accelPerSec = 2f,
        )
        assertEquals(0f, result, FLOAT_DELTA)
    }

    @Test
    fun `stepGearVelocity result stays in 0 to 1 on large dt playing`() {
        val result = stepGearVelocity(
            current = 0.5f,
            isPlaying = true,
            dtSec = 10f,
            accelPerSec = 2f,
        )
        assertTrue("Expected result in [0,1], got $result", result in 0f..1f)
    }

    @Test
    fun `stepGearVelocity result stays in 0 to 1 on large dt paused`() {
        val result = stepGearVelocity(
            current = 0.5f,
            isPlaying = false,
            dtSec = 10f,
            accelPerSec = 2f,
        )
        assertTrue("Expected result in [0,1], got $result", result in 0f..1f)
    }
}
