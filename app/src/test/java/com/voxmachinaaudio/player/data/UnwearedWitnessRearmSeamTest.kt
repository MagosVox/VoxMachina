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

package com.voxmachinaaudio.player.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Unwearied Witness — Gate F, second-round seam-coverage fixup (Logis [P0]):
 * unit coverage of [shouldRearmAdmission], the pure extraction of "should
 * [LibrarySyncManager.syncFilesystem] fire the consolidated admission-watermark nudge."
 *
 * Precedent for pure-decision extraction over a heavy `LibrarySyncManagerTest` harness
 * (Room/SAF/Context fakes): [shouldRun] in
 * [com.voxmachinaaudio.player.data.enrichment.scan.EnrichmentScanner],
 * [isSparedSidecarSeed] ([StilledVigilSparedSeedTest]), [applyQuietAnnalistGate].
 *
 * Covers each of the three admission-creating write paths this seam-test fixup exists
 * for (a P0 first-round audit found two of the three bypassing the re-arm nudge
 * entirely: the sidecar-cultured dedup repossession and the docid-rotation
 * repossession) driving the decision alone, all three together, and none.
 */
class UnwearedWitnessRearmSeamTest {

    @Test
    fun no_write_path_committed_does_not_rearm() {
        assertFalse(shouldRearmAdmission(didUpsert = false, didDedupRepossess = false, didDocidRepossess = false))
    }

    @Test
    fun saf_upsert_alone_rearms() {
        assertTrue(shouldRearmAdmission(didUpsert = true, didDedupRepossess = false, didDocidRepossess = false))
    }

    @Test
    fun dedup_repossess_alone_rearms_the_gap_this_fixup_closes() {
        // The sidecar-cultured dedup gate's MS-seed repossession — the routine path for
        // the DSD/WavPack hi-res cohort with poor MediaStore tags. A prior fixup missed
        // this write path entirely because it lives inside a `.filter{}` predicate's
        // `return@filter false` branch and never reaches the batch `toUpsert.isNotEmpty()`
        // check.
        assertTrue(shouldRearmAdmission(didUpsert = false, didDedupRepossess = true, didDocidRepossess = false))
    }

    @Test
    fun docid_rotation_repossess_alone_rearms_the_gap_this_fixup_closes() {
        // The docid-rotation repossession — a SAF provider re-issuing a different docId
        // for the same physical file carries freshly-parsed tags into the repossessed
        // row. Also missed by the prior fixup for the same `.filter{}`-predicate reason.
        assertTrue(shouldRearmAdmission(didUpsert = false, didDedupRepossess = false, didDocidRepossess = true))
    }

    @Test
    fun all_three_committed_rearms() {
        assertTrue(shouldRearmAdmission(didUpsert = true, didDedupRepossess = true, didDocidRepossess = true))
    }

    @Test
    fun any_two_of_three_rearms() {
        assertTrue(shouldRearmAdmission(didUpsert = true, didDedupRepossess = true, didDocidRepossess = false))
        assertTrue(shouldRearmAdmission(didUpsert = true, didDedupRepossess = false, didDocidRepossess = true))
        assertTrue(shouldRearmAdmission(didUpsert = false, didDedupRepossess = true, didDocidRepossess = true))
    }
}
