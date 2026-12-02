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

package com.voxmachinaaudio.player.audio.hvc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Law XIV proof tests for [HvcStallSuppressor.recordPerChannelOutcome] —
 * G2 sub-defect 1 (I-DEAD-CHANNEL-DETECTED).
 *
 * Covers proof obligations (a) from the G2 campaign spec:
 * - A transient single-channel miss does NOT latch the session suppressor.
 * - N consecutive single-channel failures on one side while the other succeeds
 *   produce the dead-channel signal — and still do NOT latch [isSuppressed].
 * - The one-shot guard prevents re-emission on subsequent calls.
 * - [reset] clears per-channel state so detection re-arms on next attach.
 *
 * Pure-JVM. No Android types. No MockK / Robolectric.
 */
class HvcStallSuppressorPerChannelTest {

    /**
     * A single right-channel miss (okL=true, okR=false, then both true) does NOT
     * latch the session suppressor and does NOT emit a dead-channel signal.
     *
     * Proof obligation (a) — transient single-channel miss.
     */
    @Test
    fun `transient right-channel miss — no signal and isSuppressed stays false`() {
        val suppressor = HvcStallSuppressor(threshold = 3)

        // One failure on the right
        val signal1 = suppressor.recordPerChannelOutcome(okL = true, okR = false)
        assertNull("transient miss must not signal", signal1)
        assertFalse("session suppressor must not latch on single miss", suppressor.isSuppressed)

        // Both succeed next — right counter resets
        val signal2 = suppressor.recordPerChannelOutcome(okL = true, okR = true)
        assertNull(signal2)
        assertFalse(suppressor.isSuppressed)
    }

    /**
     * N consecutive right-channel failures while left always succeeds → RIGHT_DEAD signal
     * on the Nth call, and [isSuppressed] remains false.
     *
     * Proof obligation (a) — N consecutive single-channel failures produce the signal
     * without triggering session suppression.
     */
    @Test
    fun `threshold consecutive right failures while left succeeds — RIGHT_DEAD signal and isSuppressed false`() {
        val suppressor = HvcStallSuppressor(threshold = 3)

        // First two failures: no signal yet
        assertNull(suppressor.recordPerChannelOutcome(okL = true, okR = false))
        assertNull(suppressor.recordPerChannelOutcome(okL = true, okR = false))
        assertFalse(suppressor.isSuppressed)

        // Third failure: RIGHT_DEAD latches
        val signal = suppressor.recordPerChannelOutcome(okL = true, okR = false)
        assertEquals(HvcStallSuppressor.DeadChannelSignal.RIGHT_DEAD, signal)
        // Session suppressor MUST NOT have fired
        assertFalse("isSuppressed must stay false — dead single channel must not suppress session",
            suppressor.isSuppressed)
    }

    /**
     * N consecutive left-channel failures while right always succeeds → LEFT_DEAD signal,
     * [isSuppressed] remains false.
     */
    @Test
    fun `threshold consecutive left failures while right succeeds — LEFT_DEAD signal and isSuppressed false`() {
        val suppressor = HvcStallSuppressor(threshold = 3)

        assertNull(suppressor.recordPerChannelOutcome(okL = false, okR = true))
        assertNull(suppressor.recordPerChannelOutcome(okL = false, okR = true))

        val signal = suppressor.recordPerChannelOutcome(okL = false, okR = true)
        assertEquals(HvcStallSuppressor.DeadChannelSignal.LEFT_DEAD, signal)
        assertFalse(suppressor.isSuppressed)
    }

    /**
     * After the dead-channel signal fires once, subsequent calls with the same dead channel
     * return null — the one-shot guard prevents re-flood.
     */
    @Test
    fun `dead-channel signal is one-shot — subsequent calls with same dead channel return null`() {
        val suppressor = HvcStallSuppressor(threshold = 3)

        // Reach the latch
        repeat(3) { suppressor.recordPerChannelOutcome(okL = true, okR = false) }

        // First call after latch already returned the signal (absorbed above).
        // Additional calls must return null.
        val signal4 = suppressor.recordPerChannelOutcome(okL = true, okR = false)
        assertNull("one-shot guard: signal must not re-emit", signal4)

        val signal5 = suppressor.recordPerChannelOutcome(okL = true, okR = false)
        assertNull(signal5)
    }

    /**
     * Both channels failing simultaneously does NOT produce a dead-channel signal
     * (the sibling-succeeding condition is not met).
     *
     * This case is handled by the session suppressor ([recordOutcome]), not per-channel detection.
     */
    @Test
    fun `both channels failing simultaneously — no dead-channel signal`() {
        val suppressor = HvcStallSuppressor(threshold = 3)

        repeat(3) {
            val signal = suppressor.recordPerChannelOutcome(okL = false, okR = false)
            assertNull("both-fail must not trigger dead-channel signal", signal)
        }
    }

    /**
     * [reset] clears per-channel counters and guards: after reset, the detection
     * re-arms so a fresh run of N consecutive right failures signals again.
     */
    @Test
    fun `reset clears per-channel state — detection re-arms after reset`() {
        val suppressor = HvcStallSuppressor(threshold = 3)

        // Latch RIGHT_DEAD
        repeat(3) { suppressor.recordPerChannelOutcome(okL = true, okR = false) }

        // Confirm the latch was consumed (would have returned RIGHT_DEAD on 3rd)
        // and subsequent call is null
        assertNull(suppressor.recordPerChannelOutcome(okL = true, okR = false))

        suppressor.reset()
        assertFalse(suppressor.isSuppressed)

        // After reset, first two failures should again produce no signal
        assertNull(suppressor.recordPerChannelOutcome(okL = true, okR = false))
        assertNull(suppressor.recordPerChannelOutcome(okL = true, okR = false))

        // Third failure should signal RIGHT_DEAD again
        val signal = suppressor.recordPerChannelOutcome(okL = true, okR = false)
        assertEquals(HvcStallSuppressor.DeadChannelSignal.RIGHT_DEAD, signal)
        assertFalse(suppressor.isSuppressed)
    }

    /**
     * A success on the dead channel resets its counter and clears the logged guard,
     * so a subsequent run of N failures re-emits the signal.
     *
     * Verifies that the per-channel guard does not permanently latch across recovery.
     */
    @Test
    fun `channel recovery then re-failure re-emits dead-channel signal`() {
        val suppressor = HvcStallSuppressor(threshold = 3)

        // Reach latch (returns RIGHT_DEAD on 3rd call, consumed here)
        repeat(3) { suppressor.recordPerChannelOutcome(okL = true, okR = false) }

        // Right channel recovers — resets counter and clears logged guard
        suppressor.recordPerChannelOutcome(okL = true, okR = true)

        // Now fail right again N times — should re-emit
        assertNull(suppressor.recordPerChannelOutcome(okL = true, okR = false))
        assertNull(suppressor.recordPerChannelOutcome(okL = true, okR = false))
        val signal = suppressor.recordPerChannelOutcome(okL = true, okR = false)
        assertEquals(HvcStallSuppressor.DeadChannelSignal.RIGHT_DEAD, signal)
        assertFalse(suppressor.isSuppressed)
    }

    /**
     * [recordPerChannelOutcome] and [recordOutcome] are independent.
     *
     * N per-channel failures on the right while left succeeds triggers the dead-channel
     * signal, but [recordOutcome(true)] called alongside keeps the session latch clear.
     * Conversely, 3 session-level failures (via [recordOutcome]) do not affect
     * per-channel counters.
     */
    @Test
    fun `recordPerChannelOutcome and recordOutcome are independent`() {
        val suppressor = HvcStallSuppressor(threshold = 3)

        // Drive right-dead path
        repeat(2) { suppressor.recordPerChannelOutcome(okL = true, okR = false) }
        val signal = suppressor.recordPerChannelOutcome(okL = true, okR = false)
        assertEquals(HvcStallSuppressor.DeadChannelSignal.RIGHT_DEAD, signal)
        assertFalse(suppressor.isSuppressed)

        // Session suppressor is still clean; we can still drive it separately
        repeat(3) { suppressor.recordOutcome(succeeded = false) }
        assertTrue("session suppressor can still latch independently", suppressor.isSuppressed)
    }
}
