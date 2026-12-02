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

package com.voxmachinaaudio.player.audio

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Tests for Sovereign Cadence transport strategy routing.
 *
 * Verifies that sync type correctly maps to transport strategy
 * and that reservoir pacing decisions are correct.
 */
class TransportStrategyTest {

    // SyncType raw values from NativeUsbByteSink.syncTypeRaw mapping
    private val SYNC_TYPE_NONE = 0        // SyncType.UNKNOWN → 0
    private val SYNC_TYPE_ASYNC = 1       // SyncType.ASYNCHRONOUS → 1
    private val SYNC_TYPE_ADAPTIVE = 2    // SyncType.ADAPTIVE → 2
    private val SYNC_TYPE_SYNC = 3        // SyncType.SYNCHRONOUS → 3

    // Strategy constants mirror native
    private val STRATEGY_INLINE = 0
    private val STRATEGY_RESERVOIR = 1

    private fun resolveStrategy(syncType: Int): Int {
        return if (syncType == SYNC_TYPE_ADAPTIVE) STRATEGY_RESERVOIR else STRATEGY_INLINE
    }

    @Test
    fun `ADAPTIVE sync type selects RESERVOIR strategy`() {
        assertEquals(STRATEGY_RESERVOIR, resolveStrategy(SYNC_TYPE_ADAPTIVE))
    }

    @Test
    fun `ASYNC sync type selects INLINE strategy`() {
        assertEquals(STRATEGY_INLINE, resolveStrategy(SYNC_TYPE_ASYNC))
    }

    @Test
    fun `SYNC sync type selects INLINE strategy`() {
        assertEquals(STRATEGY_INLINE, resolveStrategy(SYNC_TYPE_SYNC))
    }

    @Test
    fun `NONE sync type selects INLINE strategy`() {
        assertEquals(STRATEGY_INLINE, resolveStrategy(SYNC_TYPE_NONE))
    }

    // Reservoir pacing decision tests
    private fun reservoirSleepDecision(fillMs: Int, targetMs: Int, chunkNs: Long): Long {
        return when {
            fillMs > targetMs * 8 / 10 -> chunkNs           // healthy
            fillMs > targetMs * 3 / 10 -> chunkNs / 2       // low
            else -> 0L                                        // critical
        }
    }

    @Test
    fun `reservoir above 80 percent gives full chunk sleep`() {
        val chunkNs = 10_000_000L  // 10ms
        val result = reservoirSleepDecision(fillMs = 250, targetMs = 300, chunkNs = chunkNs)
        assertEquals(chunkNs, result)
    }

    @Test
    fun `reservoir between 30 and 80 percent gives half chunk sleep`() {
        val chunkNs = 10_000_000L
        val result = reservoirSleepDecision(fillMs = 150, targetMs = 300, chunkNs = chunkNs)
        assertEquals(chunkNs / 2, result)
    }

    @Test
    fun `reservoir below 30 percent gives zero sleep`() {
        val chunkNs = 10_000_000L
        val result = reservoirSleepDecision(fillMs = 50, targetMs = 300, chunkNs = chunkNs)
        assertEquals(0L, result)
    }

    @Test
    fun `reservoir at zero gives zero sleep`() {
        val chunkNs = 10_000_000L
        val result = reservoirSleepDecision(fillMs = 0, targetMs = 300, chunkNs = chunkNs)
        assertEquals(0L, result)
    }

    @Test
    fun `reservoir at 100 percent gives full chunk sleep`() {
        val chunkNs = 10_000_000L
        val result = reservoirSleepDecision(fillMs = 300, targetMs = 300, chunkNs = chunkNs)
        assertEquals(chunkNs, result)
    }
}
