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

package com.voxmachinaaudio.player.data.enrichment

import androidx.room.RoomDatabase
import androidx.room.withTransaction

/**
 * Side-effect-free-SNAPSHOT (not side-effect-free-READ — see [read]'s own
 * note) per-source coherent X/Y coverage witness for the AcoustID
 * identification leg.
 *
 * **Mirrors [com.voxmachinaaudio.player.data.loudness.LoudnessCoverageWitness]'s
 * own "one coverage Snapshot, every field named for meaning" shape**
 * — but, unlike that sibling (whose three
 * counts are read independently, uncoordinated, by its own poll caller),
 * THIS witness owns its own coherent read: [read] wraps every count in ONE
 * `db.withTransaction { }` block ("X and Y read in
 * ONE `withTransaction`... X ≤ Y literally, never a coerced 512-of-511 from
 * a deletion racing four independent count reads").
 *
 * **The corrected Y denominator.** `Y` is
 * **NOT** [PendingEnrichmentDao.count] alone — a `pending_enrichment` row is
 * born only at the fingerprint OUTCOME
 * ([PendingEnrichmentDao.recordFingerprintAndAdvance]'s own KDoc: "the row
 * is born HERE, not up-front"), so every song still waiting to be / mid-
 * fingerprint has NO row yet. `Y = pending count() + eligible-not-yet-
 * enrolled COUNT` ([FingerprintCandidateDao.countFingerprintCandidates],
 * the `WHERE pe.songId IS NULL` predicate mirrored bare — provably disjoint
 * from every pending row, so the sum never double-counts a song).
 *
 * **X excludes nothing but includes every terminal outcome, good or bad.**
 * `X = countByStage(ART) + countByStage(DONE) + countByStage(FAILED)` — ART
 * counts as "done identifying" because that stage resolves only the cover
 * *locator* (URL, not bytes), never the identity verdict itself; a
 * genuine no-match ([EnrichmentStage.FAILED]) is honestly "processed,"
 * not "identified" (this witness carries no opinion
 * on wording, only counts).
 *
 * **[Snapshot.pendingCount].**
 * The bare `pending_enrichment` table `count()`
 * — the SAME term already summed into [Snapshot.y] — exposed as its own
 * field so [EnrichmentAcquisitionStatus.missingToggleFor] can split the
 * still-open `y - x` gap into its two structurally-different components: a
 * **drainable backlog** (`pendingCount - x`, rows already at MBID/RELEASE
 * that egress/fetch can advance with NO fingerprint-compute involvement at
 * all — [com.voxmachinaaudio.player.data.enrichment.EnrichmentScanner]'s
 * own fetch admission is gated on `egressConsentEnabled` ALONE, independent
 * of the fingerprint toggle) and an **un-fingerprintable front**
 * (`y - pendingCount`, eligible-not-enrolled songs that genuinely need
 * fingerprint-compute to enroll). Without this split, `MissingPrerequisite`
 * could not distinguish "the fingerprint toggle is off, but there is
 * nothing to enroll it would even affect (backlog is draining fine)" from
 * "the fingerprint toggle is off AND that is the only thing standing
 * between here and completion" — see [EnrichmentAcquisitionStatus.missingToggleFor]'s
 * own KDoc for the derivation this field feeds.
 */
public object AcoustIdEnrichmentCoverageWitness {

    /**
     * One coherent X/Y read. `x` never exceeds `y` — both are read inside the
     * SAME transaction [read] opens, so no interleaved write (a stage
     * advance, a fresh admission) can be observed by one count and not the
     * other.
     */
    public data class Snapshot(
        /** Terminal-resolved count — [EnrichmentStage.ART]/[EnrichmentStage.DONE]/
         *  [EnrichmentStage.FAILED] rows, summed. */
        val x: Int,
        /** The true songs-needing-identification denominator —
         *  pending-table `count()` plus the eligible-not-yet-enrolled
         *  fingerprinting front. */
        val y: Int,
        /** Bare `pending_enrichment` table `count()` — the SAME term already
         *  summed into [y] above, exposed separately so the
         *  drainable-backlog/un-fingerprintable-front
         *  split in [EnrichmentAcquisitionStatus.missingToggleFor] can be
         *  computed from ONE coherent read, not a second query. */
        val pendingCount: Int,
    ) {
        /** `true` once `x` has caught up to a non-empty `y` — the terminal
         *  "All songs processed" state; the poll caller's own stop
         *  signal. A `y == 0` library is NEVER "complete" —
         *  it is [hasNothingToIdentify] instead (mirrors
         *  [com.voxmachinaaudio.player.data.loudness.LoudnessCoverageWitness.Snapshot.hasMeasurableWorkRemaining]'s
         *  own "empty denominator is its own state, not a vacuous 100%"
         *  posture). */
        public val isComplete: Boolean
            get() = y > 0 && x >= y

        /** `true` when there is genuinely nothing in scope to identify — the
         *  "Nothing to identify" state (consent off / empty library /
         *  everything excluded all collapse to `y == 0` here). */
        public val hasNothingToIdentify: Boolean
            get() = y <= 0
    }

    /**
     * Read one coherent [Snapshot] from live tables. **Not** an
     * `EnrichmentProgressStatus.fromInputs`-style pure function —
     * this IS the impure read boundary a poll loop calls once per
     * tick (mirrors
     * [com.voxmachinaaudio.player.data.enrichment.network.EnrichmentHostRateLimiter.remainingSuspensionMs]'s
     * own "impure accessor, pure derivation is a separate downstream step"
     * split). [db] is accepted as a plain [RoomDatabase] (not the concrete
     * `AppDatabase`) purely so this witness depends on the smallest Room
     * surface it actually needs (`withTransaction` is a `RoomDatabase`
     * extension) — the two DAOs passed alongside already carry every
     * table-specific dependency.
     */
    public suspend fun read(
        db: RoomDatabase,
        pendingEnrichmentDao: PendingEnrichmentDao,
        fingerprintCandidateDao: FingerprintCandidateDao,
    ): Snapshot = db.withTransaction {
        val x = pendingEnrichmentDao.countByStage(EnrichmentStage.ART) +
            pendingEnrichmentDao.countByStage(EnrichmentStage.DONE) +
            pendingEnrichmentDao.countByStage(EnrichmentStage.FAILED)
        val pendingCount = pendingEnrichmentDao.count()
        val y = pendingCount + fingerprintCandidateDao.countFingerprintCandidates()
        Snapshot(x = x, y = y, pendingCount = pendingCount)
    }
}
