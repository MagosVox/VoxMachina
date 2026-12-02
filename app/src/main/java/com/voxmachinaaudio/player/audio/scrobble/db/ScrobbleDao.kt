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

package com.voxmachinaaudio.player.audio.scrobble.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query

/**
 * DAO for the offline scrobble queue. Android-edge (Charter §I.6).
 *
 * [getAll] excludes dead-lettered rows (a dead-lettered row is never
 * resubmitted); [markDeadLettered] and [getDeadLettered] round out the
 * dead-letter surface (never a silent DELETE of user data).
 */
@Dao
interface ScrobbleDao {

    @Insert
    suspend fun insert(entry: PendingScrobbleEntity)

    @Query("DELETE FROM pending_scrobbles WHERE id = :id")
    suspend fun deleteById(id: Long)

    /**
     * Rows still eligible for submission — excludes dead-lettered rows
     * ([PendingScrobbleEntity.deadLetteredAtMs] IS NOT NULL). This is the
     * query [com.voxmachinaaudio.player.audio.scrobble.ScrobbleSubmissionWorker.doWork]
     * sweeps; a dead-lettered row never reappears here.
     */
    @Query("SELECT * FROM pending_scrobbles WHERE deadLetteredAtMs IS NULL ORDER BY timestampMs ASC")
    suspend fun getAll(): List<PendingScrobbleEntity>

    /**
     * All rows for [serviceId] regardless of dead-letter state — diagnostics/
     * visibility surface, deliberately unfiltered (unlike [getAll]).
     */
    @Query("SELECT * FROM pending_scrobbles WHERE serviceId = :serviceId ORDER BY timestampMs ASC")
    suspend fun getByServiceId(serviceId: String): List<PendingScrobbleEntity>

    /**
     * Marks row [id] dead-lettered at [deadLetteredAtMs] — excludes it from
     * future [getAll] sweeps without deleting it.
     */
    @Query("UPDATE pending_scrobbles SET deadLetteredAtMs = :deadLetteredAtMs WHERE id = :id")
    suspend fun markDeadLettered(id: Long, deadLetteredAtMs: Long)

    /** Dead-lettered rows — visibility surface (never a silent DELETE). */
    @Query("SELECT * FROM pending_scrobbles WHERE deadLetteredAtMs IS NOT NULL ORDER BY deadLetteredAtMs ASC")
    suspend fun getDeadLettered(): List<PendingScrobbleEntity>

    /**
     * Re-keys every row carrying [oldServiceId] onto [newServiceId] — the
     * scrobble-queue twin of
     * [com.voxmachinaaudio.player.data.db.NetworkTrackWitnessDao.reKeyServer].
     * Exactly one production caller, Plex-lane-gated:
     * [com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade]'s
     * `attemptReattachment` calls this, adjacent to (never joined with) its own
     * witness-re-key transaction, `if (lane == ServerLane.PLEX)` — see that
     * function's own KDoc "Cross-database isolation" paragraph for the
     * `runCatching` guard and the full rationale. The Subsonic lane mints no
     * server identity and never reattaches (a pending `subsonic:<serverId>` row
     * whose server was unenrolled simply dead-letters on the next drain, like
     * any other unenrolled serviceId). Callers pass the FULL lane-prefixed
     * serviceId (`plex:<serverId>` or `subsonic:<serverId>`, never a bare
     * `serverId`) — this DAO carries no lane-prefix knowledge of its own.
     *
     * @return the number of rows re-keyed (0 is a legitimate, non-error
     *   outcome — the abandoned identity may have owned zero pending rows).
     */
    @Query("UPDATE pending_scrobbles SET serviceId = :newServiceId WHERE serviceId = :oldServiceId")
    suspend fun reKeyService(oldServiceId: String, newServiceId: String): Int
}
