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

package com.voxmachinaaudio.player.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction

/**
 * DAO for [TlsPinEntity] . Dormant — no production caller wires this yet; a future
 * enroll/re-confirm UI is the first live producer, driven through
 * [com.voxmachinaaudio.player.network.trust.TlsTrustLadderRegistry.recordOrConfirmPin]
 * (the refresh-contract composition that keeps this table and the trust
 * ladder's in-memory mirror consistent — see that method's own KDoc; a
 * caller MUST NOT write this DAO directly and skip the mirror update, or the
 * live trust ladder will keep enforcing a stale pin until the next process
 * restart).
 */
@Dao
interface TlsPinDao {

    /**
     * Insert-or-update a TOFU pin, same read-then-write `@Transaction`
     * idiom as [ServerEndpointDossierDao.recordWitness] (composite-conflict-
     * target `ON CONFLICT` parses on a real device but not this project's
     * Robolectric JVM test double — see that method's own KDoc for the full
     * account of why this project never uses the single-statement upsert
     * form).
     *
     * First call for a `serverId`: creates the row, [TlsPinEntity.firstSeenAtMs]
     * and [TlsPinEntity.lastConfirmedAtMs] both set to [atMs] (class KDoc,
     * "born already-witnessed-once"). Subsequent calls (a settings/enroll
     * re-confirm, including the rung-4 cure path where the user explicitly
     * accepts a rotated certificate): [TlsPinEntity.spkiSha256] is
     * overwritten to [spkiSha256] and [TlsPinEntity.lastConfirmedAtMs] to
     * [atMs]; [TlsPinEntity.firstSeenAtMs] is NEVER touched again.
     */
    @Transaction
    suspend fun recordOrConfirmPin(serverId: String, spkiSha256: String, atMs: Long) {
        val rowsTouched = touchExisting(serverId, spkiSha256, atMs)
        if (rowsTouched == 0) {
            insertIfAbsent(
                TlsPinEntity(
                    serverId = serverId,
                    spkiSha256 = spkiSha256,
                    firstSeenAtMs = atMs,
                    lastConfirmedAtMs = atMs,
                ),
            )
        }
    }

    /** [recordOrConfirmPin]'s update half — see that method's KDoc. Returns
     *  the number of rows updated (0 or 1) so [recordOrConfirmPin] can tell
     *  "existing row re-confirmed" from "no row yet, must insert". Not a
     *  public entry point on its own — same discipline as
     *  [ServerEndpointDossierDao.touchExisting]. */
    @Query(
        "UPDATE tls_pin SET spkiSha256 = :spkiSha256, lastConfirmedAtMs = :atMs " +
            "WHERE serverId = :serverId"
    )
    suspend fun touchExisting(serverId: String, spkiSha256: String, atMs: Long): Int

    /** [recordOrConfirmPin]'s insert half — first-accept row creation. `IGNORE`
     *  on conflict is defensive belt-and-suspenders only — under
     *  [recordOrConfirmPin]'s own `@Transaction`, [touchExisting] having
     *  returned `0` already proves no row exists to collide with. */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIfAbsent(entity: TlsPinEntity)

    /** Single-row lookup by `serverId`. Null if this server has never
     *  completed a TOFU accept. The cold-start rehydration read
     *  [com.voxmachinaaudio.player.network.trust.TlsTrustLadderRegistry.rehydrate]
     *  is expected to use (a future `ensureWired`-idiom caller — not
     *  yet wired). */
    @Query("SELECT * FROM tls_pin WHERE serverId = :serverId")
    suspend fun byServerId(serverId: String): TlsPinEntity?

    /**
     * Purges the pin row for a server. Not yet wired — a future
     * unenroll flow is expected to call this alongside
     * [ServerEnrollmentDao.unenroll] and
     * [ServerEndpointDossierDao.deleteForServer] (same "no lifetime protection here — that invariant names
     * [ServerEnrollmentEntity] only" posture as that sibling method's own KDoc).
     */
    @Query("DELETE FROM tls_pin WHERE serverId = :serverId")
    suspend fun deleteForServer(serverId: String)

    /**
     * Startup orphan sweep — purges every `tls_pin` row whose `serverId` is NOT in [enrolledIds].
     * Closes the gap [deleteForServer] alone leaves open: a pin written by
     * [com.voxmachinaaudio.player.network.trust.TlsTrustLadderRegistry.recordOrConfirmPin]'s
     * [preWriteConfirmedPinIfNeeded][com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade]
     * pre-write, whose enrollment never committed (process death in the
     * confirm-accept→persist window), would otherwise persist forever — no
     * [ServerEnrollmentDao.unenroll] call is ever reached for a row that
     * never existed. Same "sweep against the enrolled set" shape as
     * [com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade.runStartupOrphanSweep]'s
     * keystore/Plex-keypair orphan passes, DAO-side (a single `DELETE ...
     * NOT IN` query, not a Kotlin-side diff-then-delete loop).
     *
     * **Empty-[enrolledIds] edge, documented.** An empty
     * list renders `serverId NOT IN ()`, which SQLite evaluates TRUE for
     * every row — this deletes ALL `tls_pin` rows. That is CORRECT here:
     * zero enrolled servers means every pin row is, by definition, an
     * orphan. Noted explicitly so a future caller reshaping this sweep's
     * timing (e.g. calling it before the enrollment table is populated on a
     * fresh install) understands this is not a guard gap.
     */
    @Query("DELETE FROM tls_pin WHERE serverId NOT IN (:enrolledIds)")
    suspend fun deleteOrphans(enrolledIds: List<String>)
}
