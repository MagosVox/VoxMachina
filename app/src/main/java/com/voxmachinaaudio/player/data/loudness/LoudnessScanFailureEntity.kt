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

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Upsert

/**
 * Room entity for `loudness_scan_failures` — the retry-parking ledger backing
 * the BACKFILL work-list's unreadable-file exclusion.
 *
 * **What retry-parking is.** An IO/decode failure writes
 * nothing and consumes a bounded per-track retry budget (with backoff). After
 * K failures the file is parked and disclosed in the witness as unreadable —
 * a corrupt file can never become a recurring per-session battery cost.
 * Parked files are excluded from the progress denominator with
 * disclosure. This table is that budget/parked ledger.
 *
 * **Own table, additive migration.** A song row dying on
 * library rebuild/re-key orphans its failure history, and the reconciler's
 * `deleteOrphans` then removes such rows (a re-keyed row simply re-enters the
 * work list with a fresh budget; derive-don't-latch tolerates this as a
 * conservative direction of failure, never a wrong gain, at most redundant
 * re-work). No `LoudnessAnchor`-style read-time remap is built for this
 * table — retry state is disposable bookkeeping, not a measured value worth
 * preserving across a re-key; a dropped failure count merely means the
 * re-keyed row gets K fresh attempts before re-parking, which is the SAFE
 * direction (never silently excludes a file the fresh row could actually
 * read).
 *
 * **Distinguishing the three "not in the work list" states.**
 * A songId can be absent from [com.voxmachinaaudio.player.data.db.SongDao.backfillCandidates]
 * for three structurally different reasons, and this entity's [parked] flag
 * governs only one of them:
 *  - **Measured** — a `loudness_measurements` row exists. Steady state.
 *  - **DSD** — the file's MIME is in
 *    [com.voxmachinaaudio.player.data.db.SongEntity.DSD_MIME_TYPES];
 *    excluded by the work-list query's own DSD predicate, never touching this
 *    table at all. Not a failure — the decoder was never asked to try.
 *  - **Parked (unreadable, disclosed)** — this table, [parked] = true after
 *    [FAILURE_PARK_THRESHOLD] recorded failures. A genuine decode/IO failure
 *    the engine gave up on, surfaced plainly (a disclosed count, never a
 *    silent retry loop) rather than retried forever.
 */
@Entity(tableName = "loudness_scan_failures")
data class LoudnessScanFailureEntity(
    /** The `songs.id` this failure ledger row tracks. Volatile — see class
     *  KDoc for why no anchor-stamp remap is built for this table. */
    @PrimaryKey val songId: Long,
    /** Recorded failure count since the last successful measurement (or ever,
     *  if never measured). Incremented by [LoudnessScanFailureDao.recordFailure];
     *  never decremented — a partial recovery (one successful decode after N
     *  failures) is handled by the caller deleting this row entirely on
     *  success (see [LoudnessScanFailureDao.clearOnSuccess]), not by
     *  decrementing the count. */
    val failCount: Int,
    /** Wall-clock instant of the most recent recorded failure (epoch ms) —
     *  the backoff computation's reference point. See [LoudnessRetryBackoff] for the side-effect-free
     *  backoff-eligibility function this feeds. */
    val lastFailedAtMs: Long,
    /** True once [failCount] has reached [FAILURE_PARK_THRESHOLD] — the file
     *  is excluded from [com.voxmachinaaudio.player.data.db.SongDao.backfillCandidates]
     *  and from the progress-bar
     *  denominator. A parked row is never retried automatically. It leaves
     *  the ledger only when its file changes (the sync seams delete the
     *  song's failure rows, [LoudnessScanFailureDao.deleteForSongs]: a set-aside track is re-admitted when its file
     *  changes, and only then), when its song is gone
     *  ([LoudnessScanFailureDao.deleteOrphans]), or on a successful
     *  re-measure ([LoudnessScanFailureDao.clearOnSuccess]). A manual
     *  "retry unreadable files" action is not built. */
    val parked: Boolean,
) {
    companion object {
        /** Bounded per-track retry budget. After this many recorded failures a
         *  file parks and stops consuming battery on repeat attempts.
         *  Chosen conservatively — enough attempts to ride out a
         *  transient one-off IO hiccup (a momentarily unmounted SAF volume,
         *  a race with a concurrent file move) without tolerating a
         *  genuinely corrupt/unreadable file being retried indefinitely.
         *  Tunable; no on-device fleet data yet contradicts this value. */
        const val FAILURE_PARK_THRESHOLD: Int = 3
    }
}

/**
 * DAO over `loudness_scan_failures`.
 */
@Dao
interface LoudnessScanFailureDao {

    /**
     * The low-band lane's PARKED rows: measured (a loudness row exists), the low-band scalars absent, and retry-parked.
     * They keep a valid loudness measurement, but BassPrint can never prepare them. Declared here, not on `SongDao`, only
     * so the many hand-written `SongDao` fakes stay whole; the joins and predicate are `SongDao.kt`'s own shared
     * constants, so it cannot drift from the unmeasured and ready lanes.
     */
    @Query("SELECT COUNT(*) " + com.voxmachinaaudio.player.data.db.STALE_LANE_FROM_JOINS +
        com.voxmachinaaudio.player.data.db.LOW_BAND_PARKED_WHERE)
    suspend fun countLowBandParked(): Int

    /** Point lookup — the backoff-eligibility check's input
     *  and the retry-parking lifecycle's read-before-write
     *  step. */
    @Query("SELECT * FROM loudness_scan_failures WHERE songId = :songId")
    suspend fun findBySongId(songId: Long): LoudnessScanFailureEntity?

    /**
     * Record one failure for [songId] at [nowMs]. Upserts: a first failure
     * creates the row at `failCount = 1`; a subsequent failure increments the
     * existing row's [LoudnessScanFailureEntity.failCount] and refreshes
     * [LoudnessScanFailureEntity.lastFailedAtMs]. [parked] is computed by the
     * CALLER (comparing the post-increment count against
     * [LoudnessScanFailureEntity.FAILURE_PARK_THRESHOLD]) and passed in — this
     * DAO performs no threshold logic itself, keeping the park decision in
     * one place ([LoudnessRetryBackoff] / the worker's retry-parking call
     * site) rather than duplicated between Kotlin and SQL.
     */
    @Upsert
    suspend fun upsert(row: LoudnessScanFailureEntity)

    /**
     * Clear [songId]'s failure ledger entirely on a successful measurement —
     * a partial recovery after N < threshold failures resets the budget to
     * zero rather than persisting a stale count that would park the file
     * after fewer FUTURE failures than a fresh file gets (the
     * bounded budget is per unbroken failure streak, not lifetime).
     * No-op if no row exists (the common case: most files never fail).
     */
    @Query("DELETE FROM loudness_scan_failures WHERE songId = :songId")
    suspend fun clearOnSuccess(songId: Long)

    /**
     * Delete the failure rows of [songIds] — songs whose file changed. The
     * sync seams that detect the change call this BEFORE the upsert that records the new modification time. Callers
     * chunk to the bind-parameter limit.
     */
    @Query("DELETE FROM loudness_scan_failures WHERE songId IN (:songIds)")
    suspend fun deleteForSongs(songIds: List<Long>)

    /**
     * Delete every failure row whose song no longer exists: a row dies with its
     * track, so no count includes a track that is gone. Called by the anchor reconciler's orphan pass.
     */
    @Query("DELETE FROM loudness_scan_failures WHERE songId NOT IN (SELECT id FROM songs)")
    suspend fun deleteOrphans(): Int

    /** Count of parked tracks that have no measurement: the coverage
     *  witness's "N unreadable", excluded from its denominator. A parked
     *  track that still holds a measurement (a failed re-measure) is counted as
     *  measured, never also as
     *  unreadable, so the bar never overstates coverage. It counts LIVE songs
     *  only: it shares the work list's
     *  FROM clause ([com.voxmachinaaudio.player.data.db.BACKFILL_CANDIDATE_FROM_JOINS]),
     *  so a failure row whose song is gone is no track. */
    @Query(
        "SELECT COUNT(*) " + com.voxmachinaaudio.player.data.db.BACKFILL_CANDIDATE_FROM_JOINS +
            "WHERE lm.songId IS NULL AND lsf.parked = 1",
    )
    suspend fun countParked(): Int
}

/**
 * Side-effect-free backoff-eligibility + park-decision function.
 *
 * No Room, no clock reads — testable standalone (mirrors [LoudnessAnchor]'s
 * own "no Room dependency, testable standalone" shape).
 */
internal object LoudnessRetryBackoff {

    /** Base backoff unit. Doubled per
     *  recorded failure (`failCount`), exponential — one transient hiccup
     *  waits briefly; a repeatedly-failing file waits much longer before its
     *  next attempt, right up until it parks. */
    const val BASE_BACKOFF_MS: Long = 60_000L

    /** Ceiling on the computed backoff — an exponential curve on
     *  [LoudnessScanFailureEntity.FAILURE_PARK_THRESHOLD]-bounded `failCount`
     *  never needs an unbounded wait in practice, but a ceiling keeps the
     *  computation defensive against a future threshold increase. */
    const val MAX_BACKOFF_MS: Long = 6 * 60 * 60 * 1000L // 6 hours

    /**
     * True if a file with [priorFailCount] recorded failures, last failed at
     * [lastFailedAtMs], is eligible for a fresh retry attempt at [nowMs] —
     * i.e. the exponential backoff window has elapsed. A [priorFailCount] of
     * zero (no ledger row, or a caller checking a never-failed file) is
     * always eligible (no backoff to wait out).
     *
     * **A future-dated [lastFailedAtMs] is eligible**: the stamp is
     * wall-clock, so a device clock that went backwards after the charge would otherwise hold the track out for the
     * backoff PLUS the whole rollback. It is decided here, in the one place, for both arms; [lastFailedAtMs] stays
     * wall-clock.
     */
    fun isRetryEligible(priorFailCount: Int, lastFailedAtMs: Long, nowMs: Long): Boolean {
        if (priorFailCount <= 0) return true
        if (lastFailedAtMs > nowMs) return true
        val backoffMs = backoffDurationMs(priorFailCount)
        return nowMs - lastFailedAtMs >= backoffMs
    }

    /**
     * True if [failCountAfterThisFailure] (the count AFTER incrementing for
     * the failure just recorded) has reached
     * [LoudnessScanFailureEntity.FAILURE_PARK_THRESHOLD] — the single park
     * decision point both the DAO write path and any future diagnostic
     * surface should consult (never duplicate this threshold comparison
     * elsewhere).
     */
    fun shouldPark(failCountAfterThisFailure: Int): Boolean =
        failCountAfterThisFailure >= LoudnessScanFailureEntity.FAILURE_PARK_THRESHOLD

    /** Exponential backoff duration for [failCount] recorded failures,
     *  clamped to [MAX_BACKOFF_MS]. `failCount <= 0` is not a lawful input
     *  from [isRetryEligible]'s call site (guarded there) but degenerates
     *  harmlessly to [BASE_BACKOFF_MS] rather than a negative shift if ever
     *  called directly. */
    internal fun backoffDurationMs(failCount: Int): Long {
        val exponent = (failCount - 1).coerceAtLeast(0)
        // Guard against Long overflow / absurd shift amounts before the
        // ceiling clamp — 40 doublings of a 60s base already vastly exceeds
        // MAX_BACKOFF_MS, so this cap costs nothing in practice.
        val cappedExponent = exponent.coerceAtMost(40)
        val doubled = BASE_BACKOFF_MS shl cappedExponent
        return doubled.coerceIn(BASE_BACKOFF_MS, MAX_BACKOFF_MS)
    }
}
