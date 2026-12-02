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

package com.voxmachinaaudio.player.data.enrichment.discogs

import androidx.room.RoomDatabase
import androidx.room.withTransaction

/**
 * Discogs-leg twin of
 * [com.voxmachinaaudio.player.data.enrichment.AcoustIdEnrichmentCoverageWitness]
 * — same coherent-single-transaction shape (adapted from that class's own
 * shape, not a shared base class — the birth points genuinely differ, see
 * below).
 *
 * **The birth-point difference.**
 * [PendingDiscogsEnrichmentEntity] rows are born at ADMISSION
 * ([DiscogsAdmissionCandidateDao.discogsAdmissionCandidates] /
 * [DiscogsFetchPass.admitEligibleSongs]), NOT at an outcome the way the
 * AcoustID leg's [com.voxmachinaaudio.player.data.enrichment.PendingEnrichmentEntity]
 * is — but [DiscogsFetchPass.run]'s own admission call is itself
 * `LIMIT`-bounded per pass tick (same posture
 * [com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsAdmissionCandidateDao]'s
 * own class KDoc documents for [FingerprintCandidateDao.fingerprintCandidates]'s
 * AcoustID twin), so a large library's admission still lags behind its true
 * eligible set for a time — the SAME "eligible-not-yet-admitted" gap term
 * therefore applies here too, computed by
 * [DiscogsAdmissionCandidateDao.countDiscogsAdmissionCandidates] (the exact
 * predicate [DiscogsAdmissionCandidateDao.discogsAdmissionCandidates] itself
 * admits against, bare-counted). The shape is identical to the AcoustID
 * leg's; only the underlying WHY (admission-lag vs fingerprint-compute-lag)
 * differs.
 *
 * **X has no ART stage on the Discogs leg** — [DiscogsFetchStage] is a
 * two-stage `SEARCH -> RESOLVE -> {DONE, FAILED}` pipeline (Discogs' own
 * images are out of scope), so `X = countByStage(DONE) + countByStage(FAILED)`
 * only — no third addend to sum.
 */
public object DiscogsEnrichmentCoverageWitness {

    /** Mirrors
     *  [com.voxmachinaaudio.player.data.enrichment.AcoustIdEnrichmentCoverageWitness.Snapshot]
     *  field-for-field — see that class's own KDoc for [isComplete]/
     *  [hasNothingToIdentify]'s full rationale, identical here. */
    public data class Snapshot(
        /** [DiscogsFetchStage.DONE] + [DiscogsFetchStage.FAILED] rows,
         *  summed — no ART-equivalent addend on this leg. */
        val x: Int,
        /** Pending-table `count()` plus the eligible-not-yet-admitted
         *  Discogs-search front. */
        val y: Int,
    ) {
        public val isComplete: Boolean
            get() = y > 0 && x >= y

        public val hasNothingToIdentify: Boolean
            get() = y <= 0
    }

    /** Same "impure read boundary, one coherent transaction" contract as
     *  [com.voxmachinaaudio.player.data.enrichment.AcoustIdEnrichmentCoverageWitness.read] —
     *  see that method's own KDoc. */
    public suspend fun read(
        db: RoomDatabase,
        pendingDiscogsEnrichmentDao: PendingDiscogsEnrichmentDao,
        discogsAdmissionCandidateDao: DiscogsAdmissionCandidateDao,
    ): Snapshot = db.withTransaction {
        val x = pendingDiscogsEnrichmentDao.countByStage(DiscogsFetchStage.DONE) +
            pendingDiscogsEnrichmentDao.countByStage(DiscogsFetchStage.FAILED)
        val y = pendingDiscogsEnrichmentDao.count() + discogsAdmissionCandidateDao.countDiscogsAdmissionCandidates()
        Snapshot(x = x, y = y)
    }
}
