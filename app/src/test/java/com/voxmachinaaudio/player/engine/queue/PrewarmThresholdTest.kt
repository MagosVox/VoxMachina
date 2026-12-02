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

package com.voxmachinaaudio.player.engine.queue

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Tests for time-based prewarm threshold (Hidden Constants Purification).
 *
 * The threshold is expressed as time (2000ms), not fixed frame count.
 * Frames are derived at the point of use from the output sample rate.
 */
class PrewarmThresholdTest {

    @Test
    fun `threshold at 48000Hz is 96000 frames`() {
        val frames = PrewarmController.PREWARM_THRESHOLD_MS * 48000 / 1000
        assertEquals(96000L, frames)
    }

    @Test
    fun `threshold at 44100Hz is 88200 frames`() {
        val frames = PrewarmController.PREWARM_THRESHOLD_MS * 44100 / 1000
        assertEquals(88200L, frames)
    }

    @Test
    fun `threshold at 192000Hz is 384000 frames`() {
        val frames = PrewarmController.PREWARM_THRESHOLD_MS * 192000 / 1000
        assertEquals(384000L, frames)
    }

    @Test
    fun `threshold at 96000Hz is 192000 frames`() {
        val frames = PrewarmController.PREWARM_THRESHOLD_MS * 96000 / 1000
        assertEquals(192000L, frames)
    }

    @Test
    fun `threshold is always 2 seconds regardless of rate`() {
        val rates = listOf(44100, 48000, 88200, 96000, 176400, 192000, 352800, 384000)
        for (rate in rates) {
            val frames = PrewarmController.PREWARM_THRESHOLD_MS * rate / 1000
            val durationMs = frames * 1000L / rate
            assertEquals("Threshold at ${rate}Hz must be 2000ms", 2000L, durationMs)
        }
    }
}
