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

package com.voxmachinaaudio.player.data.loudness

import com.voxmachinaaudio.player.data.loudness.scan.LoudnessAcquisitionStatus
import com.voxmachinaaudio.player.data.loudness.scan.ScanGovernor
import com.voxmachinaaudio.player.ui.viewmodel.benedictionReadyLine
import com.voxmachinaaudio.player.ui.viewmodel.benedictionShowsHighSpeedHint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Basshead's Benediction G5, build list items 4 and 5: the stale rows of all three lanes count as remaining work (so
 * Loudness Management stops reading "all measured" while any lane waits); the ONE status when only stale work remains is
 * the BACKFILL governor's verdict read with the Backfill run state; the tab's "N of M ready" is the low-band count only.
 *
 * SEAM NOTE: the shared producer itself (`PlaybackViewModel`, the viewModelScope loop that reads WorkManager and the
 * governor shell) has NO pure seam, so its branch order (disabled or nothing remaining -> null; only stale ->
 * forBackfill; else queue status) is not unit-tested here; what is pinned is each pure part it composes: `Snapshot` and
 * `LoudnessAcquisitionStatus.forBackfill`.
 */
class SharedCoverageStatusTest {

    private fun snap(total: Long, measured: Int, unreadable: Int = 0, lowBand: Int = 0, truePeak: Int = 0, dsd: Int = 0, ready: Int = 0) =
        LoudnessCoverageWitness.Snapshot(
            totalTracks = total, measuredTracks = measured, unreadableTracks = unreadable,
            staleLowBandTracks = lowBand, staleTruePeakTracks = truePeak, staleDsdDecimatorTracks = dsd,
            lowBandReadyTracks = ready,
        )

    /**
     * TA1 (what tested): a fully measured library: with no stale rows `hasMeasurableWorkRemaining` is false; with ONE
     *   stale row in any single lane (low band, true peak, DSD decimator) it is true, for each lane alone. A partial
     *   library stays true; an empty library and an all-unreadable library stay false even if a stale count were
     *   reported (zero denominator).
     * TA2 (user-observable): Loudness Management stops reading "all measured" and idle while any lane waits for a re-measure.
     * TA3 (semantics): "The producer counts the stale rows of all three lanes ... as remaining work"; INV-MS-1 cases unchanged.
     */
    @Test
    fun `a stale row in any one lane counts as remaining work`() {
        assertFalse(snap(100, 100).hasMeasurableWorkRemaining)
        assertTrue(snap(100, 100, lowBand = 1).hasMeasurableWorkRemaining)
        assertTrue(snap(100, 100, truePeak = 1).hasMeasurableWorkRemaining)
        assertTrue(snap(100, 100, dsd = 1).hasMeasurableWorkRemaining)
        assertTrue(snap(1000, 250).hasMeasurableWorkRemaining)
        assertFalse(snap(0, 0).hasMeasurableWorkRemaining)
        assertFalse(snap(5, 0, unreadable = 5, lowBand = 2).hasMeasurableWorkRemaining)
    }

    /**
     * TA1 (what tested): `onlyStaleWorkRemains` is true only for a fully measured library with a stale row in some lane;
     *   false with nothing stale, false while unmeasured tracks remain (even with stale rows), false for an empty library.
     * TA2 (user-observable): The BACKFILL verdict speaks only when it is the only work left; while the first measuring
     *   pass runs the queue scan's reading stands.
     * TA3 (semantics): "When only stale or backfill work remains, the status is the BACKFILL governor's verdict".
     */
    @Test
    fun `only stale work remains is the fully measured case`() {
        assertTrue(snap(100, 100, dsd = 3).onlyStaleWorkRemains)
        assertTrue(snap(90, 90, lowBand = 2, truePeak = 2).onlyStaleWorkRemains)
        assertFalse(snap(100, 100).onlyStaleWorkRemains)
        assertFalse(snap(100, 40, lowBand = 5).onlyStaleWorkRemains)
        assertFalse(snap(0, 0).onlyStaleWorkRemains)
    }

    /**
     * TA1 (what tested): `lowBandReadyTracks` is the DAO's own count carried verbatim (a constructor field, not derived
     *   from measured minus stale: parked rows are neither): ready 70 of 100 reads "70 of 100 tracks are prepared for BassPrint.";
     *   grouped at 1,000+: "1,200 of 2,000 tracks are prepared for BassPrint."; the true-peak and decimator stale counts do not
     *   enter it; "No track has yet been measured." when consent was never acknowledged (whatever the counts); null with no snapshot yet.
     * TA2 (user-observable): The tab's count is exactly the tracks BassPrint can act on, and says "none measured" before
     *   measurement was ever enabled.
     * TA3 (semantics): "N of M ready" from `SongDao.countLowBandReady`; never a bare percentage.
     */
    @Test
    fun `the ready count is the carried low-band ready count`() {
        val s = snap(100, 100, lowBand = 30, truePeak = 50, dsd = 7, ready = 70)
        assertEquals(70, s.lowBandReadyTracks)
        assertEquals("70 of 100 tracks are prepared for BassPrint.", benedictionReadyLine(s, consentAcknowledged = true))
        assertEquals("1,200 of 2,000 tracks are prepared for BassPrint.", benedictionReadyLine(snap(2000, 2000, lowBand = 800, ready = 1200), consentAcknowledged = true))
        assertEquals("No track has yet been measured.", benedictionReadyLine(s, consentAcknowledged = false))
        assertEquals("No track has yet been measured.", benedictionReadyLine(null, consentAcknowledged = false))
        assertNull(benedictionReadyLine(null, consentAcknowledged = true))
    }

    /**
     * TA1 (what tested): `benedictionShowsHighSpeedHint` over EVERY LoudnessAcquisitionStatus value and null: true exactly
     *   for WAITING_FOR_CHARGER and PAUSED_TO_SAVE_BATTERY; false for MEASURING, PAUSED_FOR_HEAT, PAUSED_DURING_PLAYBACK,
     *   WAITING_TO_RESUME and null. A new enum value fails here until it is classified.
     * TA2 (user-observable): The High-Speed Measurement hint appears only where that lever can shorten the wait; heat,
     *   playback and an idle wait are never told to change it.
     * TA3 (semantics): the Ergonomicus P1-2 hint rule.
     */
    @Test
    fun `the high-speed hint belongs to the charger and battery reasons only`() {
        val shows = setOf(LoudnessAcquisitionStatus.WAITING_FOR_CHARGER, LoudnessAcquisitionStatus.PAUSED_TO_SAVE_BATTERY)
        for (s in LoudnessAcquisitionStatus.entries) {
            assertEquals("$s", s in shows, benedictionShowsHighSpeedHint(s))
        }
        assertFalse(benedictionShowsHighSpeedHint(null))
        assertEquals(2, LoudnessAcquisitionStatus.entries.count { benedictionShowsHighSpeedHint(it) })
    }

    /**
     * TA1 (what tested): `LoudnessAcquisitionStatus.forBackfill`: every HaltReason gives the SAME status `fromVerdict`
     *   gives, whether or not the work is running; Admitted gives MEASURING while running and WAITING_TO_RESUME when not.
     *   WAITING_TO_RESUME is never produced by `fromVerdict`, and its label carries none of the forbidden internal
     *   vocabulary.
     * TA2 (user-observable): The status says what the re-measure is waiting for (the charger, the heat), or that it is
     *   running, or that it will resume; it never claims "Measuring" for work that is not running.
     * TA3 (semantics): "the governor's verdict plus WorkManager RUNNING"; the BACKFILL verdict, never the queue scan's.
     */
    @Test
    fun `forBackfill reads the verdict and the run state`() {
        for (reason in ScanGovernor.HaltReason.entries) {
            val halt = ScanGovernor.Verdict.Halt(reason)
            for (running in listOf(true, false)) {
                assertEquals("$reason running=$running", LoudnessAcquisitionStatus.fromVerdict(halt), LoudnessAcquisitionStatus.forBackfill(halt, running))
            }
            assertTrue(LoudnessAcquisitionStatus.fromVerdict(halt) != LoudnessAcquisitionStatus.WAITING_TO_RESUME)
        }
        val admitted = ScanGovernor.Verdict.Admitted(workerCeiling = 1)
        assertEquals(LoudnessAcquisitionStatus.MEASURING, LoudnessAcquisitionStatus.forBackfill(admitted, backfillRunning = true))
        assertEquals(LoudnessAcquisitionStatus.WAITING_TO_RESUME, LoudnessAcquisitionStatus.forBackfill(admitted, backfillRunning = false))
        assertEquals("Waiting to resume", LoudnessAcquisitionStatus.WAITING_TO_RESUME.listenerLabel)
        for (term in listOf("governor", "worker", "assay", "backfill")) {
            assertFalse(LoudnessAcquisitionStatus.WAITING_TO_RESUME.listenerLabel.contains(term, ignoreCase = true))
        }
    }
}
