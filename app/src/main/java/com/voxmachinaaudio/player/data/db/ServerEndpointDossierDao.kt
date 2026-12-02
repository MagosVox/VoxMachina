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

/** DAO for [ServerEndpointDossierEntity]. */
@Dao
interface ServerEndpointDossierDao {

    /**
     * Insert-or-update a witness, atomically incrementing [ServerEndpointDossierEntity.witnessCount]
     * rather than the caller having to read-modify-write it.
     *
     * **Read-then-write `@Transaction` default method, NOT a single
     * `INSERT ... ON CONFLICT(...) DO UPDATE` statement** — the composite
     * `(serverId, endpointClass)` conflict target form of that statement
     * (`ON CONFLICT(serverId, endpointClass)`) parses fine against a real
     * device's SQLite but raises `near "ON": syntax error` under this
     * project's Robolectric JVM test double (confirmed against the
     * SINGLE-column form [PendingEnrichmentDao.recordFingerprintAndAdvance]
     * uses, which passes under the identical Robolectric harness — the
     * multi-column conflict-target form is the specific gap). [touchExisting]
     * + [insertIfAbsent] inside one `@Transaction` gives the identical
     * atomicity guarantee (same shape as [com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementDao.remapOne]'s
     * own `@Transaction`-wrapped read-then-conditional-write default method)
     * while staying portable across both the real device and the JVM test
     * double.
     *
     * [ServerEndpointDossierEntity.lane]/[ServerEndpointDossierEntity.serverVersionOrBuild]/
     * [ServerEndpointDossierEntity.rangeSupported]/[ServerEndpointDossierEntity.attestationSource]/
     * [ServerEndpointDossierEntity.lastAttestedAtMs] are overwritten to the
     * freshest witness's values on every call (the dossier always reflects
     * the MOST RECENT probe, never an average/history); [ServerEndpointDossierEntity.witnessCount]
     * alone accumulates.
     */
    @Transaction
    suspend fun recordWitness(
        serverId: String,
        lane: ServerLane,
        endpointClass: String,
        serverVersionOrBuild: String?,
        rangeSupported: Boolean?,
        attestationSource: AttestationSource,
        attestedAtMs: Long,
        /** `null` for every Range-support witness — [ServerEndpointDossierEntity.negotiatedScheme]'s
         *  own KDoc; written non-null ONLY by [com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade]'s
         *  auth-negotiation `onNegotiated` binding on the `(serverId,
         *  "subsonic-auth")` row. Appended as the LAST parameter with a
         *  default so every pre-existing positional call site (Range-support
         *  probing) is unaffected. */
        negotiatedScheme: String? = null,
    ) {
        val rowsTouched = touchExisting(
            serverId = serverId,
            endpointClass = endpointClass,
            lane = lane,
            serverVersionOrBuild = serverVersionOrBuild,
            rangeSupported = rangeSupported,
            attestationSource = attestationSource,
            attestedAtMs = attestedAtMs,
            negotiatedScheme = negotiatedScheme,
        )
        if (rowsTouched == 0) {
            insertIfAbsent(
                ServerEndpointDossierEntity(
                    serverId = serverId,
                    lane = lane,
                    endpointClass = endpointClass,
                    serverVersionOrBuild = serverVersionOrBuild,
                    rangeSupported = rangeSupported,
                    attestationSource = attestationSource,
                    lastAttestedAtMs = attestedAtMs,
                    witnessCount = 1,
                    negotiatedScheme = negotiatedScheme,
                ),
            )
        }
    }

    /** [recordWitness]'s update half — bumps [ServerEndpointDossierEntity.witnessCount]
     *  by exactly 1 and overwrites the verdict columns. Returns the number of
     *  rows updated (0 or 1) so [recordWitness] can tell "existing row
     *  touched" from "no row yet, must insert". Not a public entry point on
     *  its own — a caller invoking this directly on an absent row silently
     *  no-ops (SQL `UPDATE` semantics), which is why [recordWitness] is the
     *  sole intended caller. */
    @Query(
        "UPDATE server_endpoint_dossier SET " +
            "lane = :lane, serverVersionOrBuild = :serverVersionOrBuild, rangeSupported = :rangeSupported, " +
            "attestationSource = :attestationSource, lastAttestedAtMs = :attestedAtMs, " +
            "witnessCount = witnessCount + 1, negotiatedScheme = :negotiatedScheme " +
            "WHERE serverId = :serverId AND endpointClass = :endpointClass"
    )
    suspend fun touchExisting(
        serverId: String,
        endpointClass: String,
        lane: ServerLane,
        serverVersionOrBuild: String?,
        rangeSupported: Boolean?,
        attestationSource: AttestationSource,
        attestedAtMs: Long,
        negotiatedScheme: String?,
    ): Int

    /** [recordWitness]'s insert half — first-witness row creation, born
     *  already at [ServerEndpointDossierEntity.witnessCount] `1` (class KDoc).
     *  `IGNORE` on conflict is a defensive belt-and-suspenders only: under
     *  [recordWitness]'s own `@Transaction`, [touchExisting] having returned
     *  `0` already proves no row exists to collide with. */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIfAbsent(entity: ServerEndpointDossierEntity)

    /** Single-row lookup by the composite key. Null if this endpoint class
     *  has never been witnessed for this server. */
    @Query("SELECT * FROM server_endpoint_dossier WHERE serverId = :serverId AND endpointClass = :endpointClass")
    suspend fun byKey(serverId: String, endpointClass: String): ServerEndpointDossierEntity?

    /** Every witnessed endpoint class for a server — diagnostic/settings use. */
    @Query("SELECT * FROM server_endpoint_dossier WHERE serverId = :serverId")
    suspend fun allForServer(serverId: String): List<ServerEndpointDossierEntity>

    /**
         * Purges every dossier row for a server. A future unenroll flow is expected
         * to call this alongside [ServerEnrollmentDao.unenroll] so a removed
         * server's stale Range-support history does not linger forever under a
         * `serverId` nothing will ever witness again (the dossier itself carries no
         * lifetime protection; only [ServerEnrollmentEntity] does).
         */
    @Query("DELETE FROM server_endpoint_dossier WHERE serverId = :serverId")
    suspend fun deleteForServer(serverId: String)

    /**
         * Purges a single `(serverId, endpointClass)` dossier row — mirrors
         * [deleteForServer]'s exact shape, scoped to one endpoint class rather
         * than every row for a server. Its ONLY production caller is
         * [com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade.editCredentials],
         * clearing the `(serverId, "subsonic-download")` verdict on a successful
         * Subsonic credential edit so it re-learns on the next browse (the
         * per-user `downloadRole` truth this row carries is keyed server-global,
         * sufficient only while one enrollment row = one identity — see that call
         * site's own KDoc). No-op (0 rows affected) if the row was never witnessed.
         */
    @Query("DELETE FROM server_endpoint_dossier WHERE serverId = :serverId AND endpointClass = :endpointClass")
    suspend fun deleteForEndpoint(serverId: String, endpointClass: String)
}
