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

package com.voxmachinaaudio.player.data.loudness.scan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Released Measure G3b (W2, invariant I26): [LoudnessDecodeBroker.scanActiveRecently], driven by an injected
 * monotonic clock. No real time is read anywhere in this class.
 */
class LoudnessDecodeBrokerScanActiveRecentlyTest {

    private var now = 1_000_000L
    private fun broker() = LoudnessDecodeBroker(clock = { now })

    @Test
    fun `the window is two coverage poll intervals, twenty seconds`() {
        assertEquals(20_000L, LoudnessDecodeBroker.SCAN_ACTIVE_WINDOW_MS)
        assertEquals(2 * LoudnessDecodeBroker.COVERAGE_POLL_INTERVAL_MS, LoudnessDecodeBroker.SCAN_ACTIVE_WINDOW_MS)
    }

    /** I26: a broker that never saw a scan claim reads not-recent, whatever the clock says. */
    @Test
    fun `never stamped reads false at any clock`() {
        val broker = broker()
        assertFalse(broker.scanActiveRecently)
        now += 10_000_000L
        assertFalse(broker.scanActiveRecently)
        now = 0L
        assertFalse(broker.scanActiveRecently)
    }

    /** I26: a claim held now is active however far the clock runs (a decode longer than the window). */
    @Test
    fun `a held claim reads true at any clock`() {
        val broker = broker()
        assertTrue(broker.tryClaimForScan(1L))
        assertTrue(broker.scanActiveRecently)
        now += 60_000L
        assertTrue(broker.scanActiveRecently)
        now += 10_000_000L
        assertTrue(broker.scanActiveRecently)
        broker.releaseScanClaim(1L)
    }

    /** I26: a fast decode (claim and release 40 ms apart) is still recent 10 s later and not 25 s later. */
    @Test
    fun `a 40 ms decode reads true ten seconds later and false twenty-five seconds later`() {
        val broker = broker()
        assertTrue(broker.tryClaimForScan(1L))
        now += 40L
        broker.releaseScanClaim(1L)
        assertTrue("just released", broker.scanActiveRecently)
        now += 10_000L
        assertTrue("10 s after the release", broker.scanActiveRecently)
        now += 15_000L
        assertFalse("25 s after the release", broker.scanActiveRecently)
    }

    @Test
    fun `the window edge is exclusive at exactly twenty seconds after the last stamp`() {
        val broker = broker()
        assertTrue(broker.tryClaimForScan(1L))
        broker.releaseScanClaim(1L)
        now += LoudnessDecodeBroker.SCAN_ACTIVE_WINDOW_MS - 1
        assertTrue(broker.scanActiveRecently)
        now += 1
        assertFalse(broker.scanActiveRecently)
    }

    /** I26: a 60 s decode with the claim still held reads true throughout, and for one window after its release. */
    @Test
    fun `a sixty second decode with the claim held reads true throughout`() {
        val broker = broker()
        assertTrue(broker.tryClaimForScan(1L))
        for (second in 1..60) {
            now += 1_000L
            assertTrue("held at +${second}s", broker.scanActiveRecently)
        }
        broker.releaseScanClaim(1L)
        assertTrue("stamped at the release", broker.scanActiveRecently)
        now += LoudnessDecodeBroker.SCAN_ACTIVE_WINDOW_MS
        assertFalse(broker.scanActiveRecently)
    }

    /** I26: a claim that fails (an assay holds the song) does not stamp, so it never makes a stale reading recent. */
    @Test
    fun `a failed claim does not stamp`() {
        val broker = broker()
        assertTrue(broker.tryClaimForScan(1L))
        broker.releaseScanClaim(1L) // stamp at t0
        broker.assayStarted(2L)
        now += 15_000L
        assertFalse("the assay holds song 2: the claim fails", broker.tryClaimForScan(2L))
        now += 10_000L // 25 s after the only real stamp; 10 s after the failed attempt
        assertFalse("a failed claim must not have re-stamped the window", broker.scanActiveRecently)
    }

    /** A failed claim on a never-stamped broker leaves it never-stamped. */
    @Test
    fun `a failed claim on a fresh broker leaves it false`() {
        val broker = broker()
        broker.assayStarted(7L)
        assertFalse(broker.tryClaimForScan(7L))
        assertFalse(broker.scanActiveRecently)
    }

    /** A release of a claim that was never held is a no-op and does not stamp. */
    @Test
    fun `releasing an unheld claim does not stamp`() {
        val broker = broker()
        broker.releaseScanClaim(99L)
        assertFalse(broker.scanActiveRecently)
    }
}
