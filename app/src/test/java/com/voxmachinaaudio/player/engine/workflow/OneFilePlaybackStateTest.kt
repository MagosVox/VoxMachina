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

package com.voxmachinaaudio.player.engine.workflow

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure Kotlin tests for [OneFilePlaybackState] enum properties.
 */
class OneFilePlaybackStateTest {

    // ---- isTerminal ----

    @Test
    fun `COMPLETED is terminal`() {
        assertTrue(OneFilePlaybackState.COMPLETED.isTerminal)
    }

    @Test
    fun `STOPPED is terminal`() {
        assertTrue(OneFilePlaybackState.STOPPED.isTerminal)
    }

    @Test
    fun `FAILED is terminal`() {
        assertTrue(OneFilePlaybackState.FAILED.isTerminal)
    }

    @Test
    fun `REJECTED is terminal`() {
        assertTrue(OneFilePlaybackState.REJECTED.isTerminal)
    }

    @Test
    fun `IDLE is not terminal`() {
        assertFalse(OneFilePlaybackState.IDLE.isTerminal)
    }

    @Test
    fun `SOURCE_SELECTED is not terminal`() {
        assertFalse(OneFilePlaybackState.SOURCE_SELECTED.isTerminal)
    }

    @Test
    fun `PROBING is not terminal`() {
        assertFalse(OneFilePlaybackState.PROBING.isTerminal)
    }

    @Test
    fun `READY is not terminal`() {
        assertFalse(OneFilePlaybackState.READY.isTerminal)
    }

    @Test
    fun `BUILDING_PIPELINE is not terminal`() {
        assertFalse(OneFilePlaybackState.BUILDING_PIPELINE.isTerminal)
    }

    @Test
    fun `PIPELINE_READY is not terminal`() {
        assertFalse(OneFilePlaybackState.PIPELINE_READY.isTerminal)
    }

    @Test
    fun `PLAYING is not terminal`() {
        assertFalse(OneFilePlaybackState.PLAYING.isTerminal)
    }

    @Test
    fun `STOPPING is not terminal`() {
        assertFalse(OneFilePlaybackState.STOPPING.isTerminal)
    }

    // ---- isActive ----

    @Test
    fun `PROBING is active`() {
        assertTrue(OneFilePlaybackState.PROBING.isActive)
    }

    @Test
    fun `BUILDING_PIPELINE is active`() {
        assertTrue(OneFilePlaybackState.BUILDING_PIPELINE.isActive)
    }

    @Test
    fun `PLAYING is active`() {
        assertTrue(OneFilePlaybackState.PLAYING.isActive)
    }

    @Test
    fun `STOPPING is active`() {
        assertTrue(OneFilePlaybackState.STOPPING.isActive)
    }

    @Test
    fun `IDLE is not active`() {
        assertFalse(OneFilePlaybackState.IDLE.isActive)
    }

    @Test
    fun `SOURCE_SELECTED is not active`() {
        assertFalse(OneFilePlaybackState.SOURCE_SELECTED.isActive)
    }

    @Test
    fun `READY is not active`() {
        assertFalse(OneFilePlaybackState.READY.isActive)
    }

    @Test
    fun `PIPELINE_READY is not active`() {
        assertFalse(OneFilePlaybackState.PIPELINE_READY.isActive)
    }

    @Test
    fun `COMPLETED is not active`() {
        assertFalse(OneFilePlaybackState.COMPLETED.isActive)
    }

    @Test
    fun `STOPPED is not active`() {
        assertFalse(OneFilePlaybackState.STOPPED.isActive)
    }

    @Test
    fun `FAILED is not active`() {
        assertFalse(OneFilePlaybackState.FAILED.isActive)
    }

    @Test
    fun `REJECTED is not active`() {
        assertFalse(OneFilePlaybackState.REJECTED.isActive)
    }
}
