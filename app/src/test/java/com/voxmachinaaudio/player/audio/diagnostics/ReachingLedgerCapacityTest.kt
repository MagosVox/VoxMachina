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

package com.voxmachinaaudio.player.audio.diagnostics

import com.voxmachinaaudio.player.audio.UsbIsoMath
import com.voxmachinaaudio.player.engine.session.PacedStreamingSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Reaching Ledger -- the integrity ledger is sized from the capacity native
 * actually holds, so it reaches back a whole reservoir for every sync type.
 *
 * Hand figures (native opens a reservoir of ceil(bytes-per-ms) x 60,000 ms, 50 MB cap):
 * - 44.1 kHz / 16-bit / 2 ch: 4 B/frame; native ceils 176.4 B/ms to 177; 177 x 60,000 =
 *   10,620,000 B. Checkpoint interval = alignedChunkFrames(44100, 1000) = 441 frames x 4 B
 *   = 1764 B. 10,620,000 / 1764 = 6020 (floor, remainder 720); + 64 = 6084.
 * - 96 kHz / 32-bit / 2 ch: 8 B/frame; 768 B/ms x 60,000 = 46,080,000 B (under 50 MB).
 *   Interval = 960 frames x 8 B = 7680 B. 46,080,000 / 7680 = 6000 exactly; + 64 = 6064.
 * - Override 100 MB = 104,857,600 B at the 1764 B interval: 104,857,600 / 1764 = 59,443
 *   (remainder 148); + 64 = 59,507.
 * - Adaptive at the default, 44.1/16/2: the struck Kotlin model gave 176 x 60,000 =
 *   10,584,000 B (it floored 176.4); / 1764 = 6000; + 64 = 6064, the historical floor.
 * - Zero capacity (no reservoir read): the 4096 fallback.
 * - The defect: a 4096-entry ledger holds 4096 x 10 ms = 40.96 s of a 60 s ring.
 */
class ReachingLedgerCapacityTest {

    private fun intervalBytes(rateHz: Int, bytesPerFrame: Int): Int =
        UsbIsoMath.alignedChunkFrames(rateHz, 1000) * bytesPerFrame

    /**
     * Fill a ledger the way a session does: one entry per interval, a full native ring
     * plus one chunk (the producer is a whole reservoir ahead of the drain checkpoint),
     * then look up the position a full ring behind the newest entry.
     */
    private fun oldestRingPositionFound(ledgerCapacity: Int, nativeCapacityBytes: Int, interval: Int): Boolean {
        val ledger = IntegrityLedger(ledgerCapacity)
        val ringChunks = nativeCapacityBytes / interval
        val appended = ringChunks + 1
        for (k in 1..appended) {
            ledger.append(k.toLong() * interval, k.toLong())
        }
        // Newest = appended * interval; the native checkpoint sits a full ring behind it.
        val checkpoint = (appended - ringChunks).toLong() * interval
        assertEquals(interval.toLong(), checkpoint)
        return ledger.lookup(0, checkpoint) != null
    }

    // TA1 (what tested): the sizing function returns nativeCapacity / interval + 64 for a
    //   synchronous session at 44.1/16/2 (10,620,000 / 1764 = 6020, +64 = 6084) and at 96/32/2
    //   (46,080,000 / 7680 = 6000, +64 = 6064), for a 100 MB override (59,507), and 4096 for a
    //   zero capacity read.
    // TA2: the Pipeline Card's INTEGRITY stage and the Advanced Diagnostics block stay on screen
    //   for a synchronous DAC's whole session instead of vanishing after about 41 seconds.
    // TA3: Rite of the Reaching Ledger I1 (ledger reaches back at least the whole native
    //   reservoir) and I2 (sized from the capacity native holds); charter.md fidelity truth.
    // Fails if: the sizing reads the Kotlin budget (0 for SYNCHRONOUS) instead of the capacity
    //   passed in, or the +64 margin or the 4096 fallback changes.
    @Test
    fun `sizing follows the native capacity for synchronous rates, overrides and the zero fallback`() {
        assertEquals(1764, intervalBytes(44_100, 4))
        assertEquals(7680, intervalBytes(96_000, 8))

        assertEquals(6020 + 64, PacedStreamingSession.integrityLedgerCapacity(10_620_000, 1764))
        assertEquals(6000 + 64, PacedStreamingSession.integrityLedgerCapacity(46_080_000, 7680))
        assertEquals(59_443 + 64, PacedStreamingSession.integrityLedgerCapacity(100 * 1024 * 1024, 1764))
        assertEquals(4096, PacedStreamingSession.integrityLedgerCapacity(0, 1764))
    }

    // TA1 (what tested): for an adaptive session at the default depth at 44.1/16/2 the figure the struck
    //   Kotlin model gave was 44,100 x 4 B x 60 s = 10,584,000 B / 1764 + 64 = 6000 + 64 =
    //   6064 (hand literal, kept as the historical floor); the sizing, fed the capacity native holds for
    //   that geometry (ReservoirCapacityFor(177, 4, 0) = 10,620,000 B), is 6084 -- no smaller than that
    //   floor -- and the capacity is a GIVEN native figure, not a TransportBudget field.
    // TA2: an adaptive DAC's integrity readout keeps at least the depth it has today.
    // TA3: Rite of the Reaching Ledger I3 (an adaptive/asynchronous session at the default depth gets a
    //   ledger at least as deep as before); Rite of the True Reservoir I3 (no Kotlin model of the ring: the
    //   budget carries no reservoir figure, native's capacity is the only source).
    // Fails if: the new sizing yields fewer entries than the historical 6064, or the capacity read stops
    //   being the argument that sizes the ledger.
    @Test
    fun `adaptive session at the default depth is no shallower than the historical figure`() {
        val interval = intervalBytes(44_100, 4)
        assertEquals(1764, interval)
        val historicalFloor = 10_584_000 / interval + 64   // the struck model: 44,100 x 4 B x 60 s, exactly
        assertEquals(6064, historicalFloor)
        val nativeHeld = 10_620_000   // native's ReservoirCapacityFor(177, 4, 0): 177 B/ms x 60,000 ms, aligned to 4
        assertEquals(6084, PacedStreamingSession.integrityLedgerCapacity(nativeHeld, interval))
        assertTrue(PacedStreamingSession.integrityLedgerCapacity(nativeHeld, interval) >= historicalFloor)
        // The defect's source (the synchronous budget reporting no reservoir) no longer exists: the budget has no reservoir field.
    }

    // TA1 (what tested): a real IntegrityLedger of the sized capacity, after one append per
    //   interval across a full native ring plus one chunk (6021 entries at 44.1/16/2; 6001 at
    //   96/32/2), still holds the oldest position a full ring behind the newest (position 1764
    //   resp. 7680): a hit.
    // TA2: the native checkpoint, taken about a full ring (60 s) behind the newest ledger entry,
    //   always finds its entry, so the INTEGRITY stage never vanishes mid-session.
    // TA3: Rite of the Reaching Ledger I1; Sealed Witness correlation contract (IntegrityLedger
    //   lookup keyed on (generation, cumulativeBytes)).
    // Fails if: the sizing returns fewer entries than the ring holds.
    @Test
    fun `a ledger sized from native capacity finds the checkpoint a full ring behind`() {
        val cap441 = PacedStreamingSession.integrityLedgerCapacity(10_620_000, 1764)
        assertTrue(oldestRingPositionFound(cap441, 10_620_000, 1764))

        val cap96 = PacedStreamingSession.integrityLedgerCapacity(46_080_000, 7680)
        assertTrue(oldestRingPositionFound(cap96, 46_080_000, 7680))

        val capOverride = PacedStreamingSession.integrityLedgerCapacity(100 * 1024 * 1024, 1764)
        assertTrue(oldestRingPositionFound(capOverride, 100 * 1024 * 1024, 1764))
    }

    // TA1 (what tested): the control -- the OLD sizing for a synchronous session (4096 entries)
    //   under the same load (6021 / 6001 appends) has evicted the oldest ring position: a miss.
    //   Also the 4096 ledger's 4096 x 10 ms = 40.96 s horizon against the 60 s ring.
    // TA2: reproduces the field defect (integrity readout vanishing after about 41 s on a
    //   synchronous DAC), proving the test above can fail.
    // TA3: Rite of the Reaching Ledger, The Fault (validated at 0033d3121).
    // Fails if: the control stops missing (the harness no longer reproduces the defect).
    @Test
    fun `control - a 4096 ledger misses the checkpoint a full ring behind`() {
        assertEquals(false, oldestRingPositionFound(4096, 10_620_000, 1764))
        assertEquals(false, oldestRingPositionFound(4096, 46_080_000, 7680))

        // The newest entries are still there: only the ring-deep one is lost.
        val ledger = IntegrityLedger(4096)
        for (k in 1..6021) ledger.append(k.toLong() * 1764, k.toLong())
        assertNotNull(ledger.lookup(0, 6021L * 1764))
        assertNull(ledger.lookup(0, 1764L))
    }
}
