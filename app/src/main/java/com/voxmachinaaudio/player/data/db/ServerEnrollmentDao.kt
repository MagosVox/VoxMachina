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
import kotlinx.coroutines.flow.Flow

/**
 * DAO for [ServerEnrollmentEntity] — the enrolled native-tongue server store.
 *
 * **Deletion by construction.** This interface declares exactly ONE deletion
 * primitive, [unenroll], keyed by the caller-supplied `serverId` — no
 * age-based, last-seen-based, or absence-reconciliation delete query exists
 * here. [unenroll] is to be wired only to an explicit, user-confirmed
 * "remove this server" action; nothing in this file can silently prune
 * a row a scan window or app restart merely failed to re-observe (there is
 * no re-observation concept for an enrolled row at all — enrollment is not
 * discovery).
 */
@Dao
interface ServerEnrollmentDao {

    /** Reactive snapshot of every enrolled server, oldest-enrolled first. */
    @Query("SELECT * FROM enrolled_server ORDER BY createdAt ASC")
    fun observeAll(): Flow<List<ServerEnrollmentEntity>>

    /** One-shot snapshot, used by tests and non-reactive callers (e.g. the
     *  coordinator's second input). */
    @Query("SELECT * FROM enrolled_server ORDER BY createdAt ASC")
    suspend fun all(): List<ServerEnrollmentEntity>

    /** Single-row lookup by the stable key — the read side of the egress
     *  admission check's identity match (hostAuthority is read off the
     *  returned row, never cached). Null if `serverId` is not enrolled. */
    @Query("SELECT * FROM enrolled_server WHERE serverId = :serverId")
    suspend fun byServerId(serverId: String): ServerEnrollmentEntity?

    /**
     * Enroll a server, or re-enroll (full-row replace) an already-enrolled
     * `serverId`. `REPLACE` is deliberate here (unlike
     * [LibraryRootDao.add]'s `IGNORE`) — a re-enroll is expected to carry a
     * fresh [ServerEnrollmentEntity.friendlyName]/[ServerEnrollmentEntity.hostAuthority]
     * from whatever re-ran the enrollment flow, and this table carries no
     * sibling mutable state a blind replace could blank (contrast
     * [LibraryRootEntity.volumeUuid]'s back-fill dance, which exists
     * precisely because `IGNORE` silently no-ops a re-grant on that table).
     *
     * `entity.hostAuthority` MUST already be
     * [com.voxmachinaaudio.player.network.util.EgressPolicy]-canonical —
     * see [ServerEnrollmentEntity.hostAuthority]'s own KDoc for the exact
     * contract. This DAO performs no normalization of its own.
     */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun enroll(entity: ServerEnrollmentEntity)

    /**
     * The sole lawful writer of [ServerEnrollmentEntity.hostAuthority] after
     * initial enrollment — the egress read-key (class KDoc). Deliberately
     * narrow (this column only) so a URL-authority edit is transactional
     * with the egress-authorizing column without disturbing [ServerEnrollmentEntity.friendlyName]
     * or [ServerEnrollmentEntity.createdAt]. No-op if `serverId` is not
     * enrolled.
     *
     * `hostAuthority` MUST already be
     * [com.voxmachinaaudio.player.network.util.EgressPolicy]-canonical
     * (same contract as [enroll]) — this query performs no normalization of
     * its own.
     */
    @Query("UPDATE enrolled_server SET hostAuthority = :hostAuthority WHERE serverId = :serverId")
    suspend fun updateHostAuthority(serverId: String, hostAuthority: String)

    /**
     * Explicit, user-initiated removal — the ONLY deletion path this DAO
     * exposes (class KDoc). Callers are expected to also purge the
     * matching [com.voxmachinaaudio.player.network.credential.NetworkCredentialKeystore]
     * row for `serverId` in the same user action (no production caller exists
     * yet; this DAO ships dormant).
     */
    @Query("DELETE FROM enrolled_server WHERE serverId = :serverId")
    suspend fun unenroll(serverId: String)

    /**
     * The sole lawful writer of [ServerEnrollmentEntity.needsCredentials] —
     * see [ServerEnrollmentEntity]'s own KDoc. Narrow
     * single-column update, same idiom as [updateHostAuthority]. No-op if
     * `serverId` is not enrolled.
     */
    @Query("UPDATE enrolled_server SET needsCredentials = :value WHERE serverId = :serverId")
    suspend fun setNeedsCredentials(serverId: String, value: Boolean)

    /**
     * The sole lawful writer of [ServerEnrollmentEntity.credentialRejected].
     * Narrow single-column update, same
     * idiom as [updateHostAuthority]. No-op if `serverId` is not enrolled.
     */
    @Query("UPDATE enrolled_server SET credentialRejected = :value WHERE serverId = :serverId")
    suspend fun setCredentialRejected(serverId: String, value: Boolean)

    /**
     * Every enrolled row sharing [hostAuthority] under [lane], oldest-first —
     * the art-interceptor authority→serverId
     * bridge ([com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade]).
     * Dual-mouth servers mean [hostAuthority]
     * alone is never unique; ordering oldest-first gives a deterministic
     * tie-break (the facade's own KDoc names the rule: oldest enrollment
     * under [lane] wins) without this DAO taking a position on WHY a caller
     * would ever hold two same-authority same-lane rows (not expected in
     * practice — the enrollment facade does not itself produce that state —
     * but the schema does not forbid it, so a caller must resolve it, not
     * this query).
     *
     * **Blocking (non-suspend, non-Flow), same idiom as [isEnrolledHostAuthorityBlocking]
     * immediately below** — the sole caller,
     * [com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade.resolveArtProvider],
     * is invoked from [com.voxmachinaaudio.player.network.NetworkArtAuthInterceptor]'s
     * synchronous `intercept(chain)` on an OkHttp dispatcher-pool thread — not
     * a suspend context. A fresh query on every call (never a cached
     * authority→serverId map) is the whole point.
     */
    @Query("SELECT * FROM enrolled_server WHERE hostAuthority = :hostAuthority AND lane = :lane ORDER BY createdAt ASC")
    fun byHostAuthorityAndLaneBlocking(hostAuthority: String, lane: ServerLane): List<ServerEnrollmentEntity>

    /**
     * Blocking (non-suspend, non-Flow) hostAuthority membership check.
     * [com.voxmachinaaudio.player.network.util.EgressPolicy]'s
     * enrolled-admission sub-mechanism is consulted from OkHttp
     * interceptor threads and blocking stream-open call sites that are not
     * suspend contexts (see that object's own KDoc for the full sync-vs-
     * suspend design note); every one of those call sites already runs on an
     * IO-classed thread (OkHttp dispatcher pool, `Dispatchers.IO`-bound
     * decode/discovery work), so a synchronous Room query executed there is
     * safe by the same standard [byServerId]'s suspend form already assumes.
     * Room runs a non-suspend, non-Flow `@Query` synchronously on the calling
     * thread — this IS a direct read against the live table on every call,
     * never a cached/derived copy (identity-parity requirement).
     */
    @Query("SELECT EXISTS(SELECT 1 FROM enrolled_server WHERE hostAuthority = :hostAuthority)")
    fun isEnrolledHostAuthorityBlocking(hostAuthority: String): Boolean

    /**
     * Blocking (non-suspend, non-Flow) lane-membership existence check —
     * the read side of
     * [com.voxmachinaaudio.player.network.util.EgressPolicy]'s
     * LANE-EXISTENCE oracle (`installPlexLaneOracle`). Same idiom as
     * [isEnrolledHostAuthorityBlocking] immediately above — invoked from
     * [com.voxmachinaaudio.player.network.security.SsrfGuardInterceptor]'s
     * synchronous `intercept(chain)` on an OkHttp dispatcher-pool thread, a
     * fresh direct read on every call, never a cached count.
     */
    @Query("SELECT EXISTS(SELECT 1 FROM enrolled_server WHERE lane = :lane)")
    fun existsAnyEnrolledForLaneBlocking(lane: ServerLane): Boolean
}
