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

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [LoudnessMeasurementEntity.carriesSamplePeak] — Rite of the True Boundary,
 * G1 (`memory/proposed/campaign_rite_of_the_true_boundary.md` §6 G1): the
 * standing predicate that puts a row in the stale-measurement lane. Plain
 * JUnit; the entity's predicate is a pure function of [measuredAtMs].
 */
class LoudnessMeasurementEntityTest {

    private fun row(measuredAtMs: Long) = LoudnessMeasurementEntity(
        songId = 1L,
        fingerprint = "x|y|0",
        bitDepth = 16,
        sampleRate = 44_100,
        mimeType = "audio/flac",
        fileSize = 1L,
        integratedLufs = -20.0,
        truePeakDbtp = -2.0,
        measuredAtMs = measuredAtMs,
        provenance = LoudnessProvenance.SCANNED,
    )

    /**
     * TA1 (what tested): Builds two rows differing only in measuredAtMs —
     *   TRUE_PEAK_CUTOFF_MS − 1 and TRUE_PEAK_CUTOFF_MS exactly — and
     *   asserts carriesSamplePeak() is true for the first and false for the
     *   second: the predicate is strictly `<` the cutoff.
     * TA2 (user-observable): A track measured one millisecond before the
     *   cure's build date is re-measured by the stale lane and gets its
     *   true peak; a track measured at or after it is never re-decoded,
     *   so no listener pays a second decode for a figure that is already
     *   true.
     * TA3 (semantics): Preserves §6 G1 (Rite of the True Boundary): the
     *   stale lane is keyed by one standing predicate shared by
     *   SongDao.staleTruePeakCandidates (`measuredAtMs < cutoff`),
     *   BackfillWorker and QueueDomainScanner — this pins the boundary
     *   those writers agree on.
     */
    @Test
    fun `carriesSamplePeak is true one millisecond before the cutoff and false at it`() {
        assertTrue(row(LoudnessMeasurementEntity.TRUE_PEAK_CUTOFF_MS - 1).carriesSamplePeak())
        assertFalse(row(LoudnessMeasurementEntity.TRUE_PEAK_CUTOFF_MS).carriesSamplePeak())
    }
}
