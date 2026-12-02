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

/**
 * DAO for [AbandonedServerIdentityEntity]. Minimal by design: write-at-unenroll,
 * read-by-(`lane`, `serverFingerprint`) (the reattachment trigger),
 * delete-on-reattach.
 */
@Dao
interface AbandonedServerIdentityDao {

    /**
     * Written by [com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade.unenroll],
     * BEFORE the [ServerEnrollmentDao.unenroll] delete, from the row about to
     * be removed. `REPLACE` on conflict is defensive-only — `serverId` is
     * minted fresh per enroll (never reused), so a genuine collision is not
     * expected; a defensive replace is still strictly safer than `IGNORE`
     * here (a stale dead-letter row must never survive a fresh write for the
     * same key).
     */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(entity: AbandonedServerIdentityEntity)

    /** Address-keyed read — every abandoned row sharing [hostAuthority].
     *  **No production caller** — [com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade.unenroll]
     *  only INSERTs a dead-letter row, never reads one back by address, and
     *  the reattachment trigger sources by identity ([byFingerprintAndLane]).
     *  Kept as a test-only diagnostic/assertion surface — and specifically the
     *  ONLY read that can see a null-fingerprint (legacy) row, which
     *  [byFingerprintAndLane] cannot (SQLite `serverFingerprint = NULL` never
     *  matches, and its parameter is non-null) — plus the cross-lane count reads.
     *  This query's backing index
     *  (`index_abandoned_server_identity_hostAuthority`) was dropped by
     *  `MIGRATION_38_39` as vestigial; the query runs as an unindexed scan,
     *  the deliberate, lawful shape for a diagnostic read over so few rows
     *  (the `(lane, serverFingerprint)` index added to `MIGRATION_38_39` does
     *  NOT cover a `hostAuthority`-alone predicate, by intent). See
     *  [byFingerprintAndLane]'s own KDoc for why a moved server's dead-letter
     *  row is invisible to a lookup keyed to the enrolling call's NEW
     *  address. */
    @Query("SELECT * FROM abandoned_server_identity WHERE hostAuthority = :hostAuthority")
    suspend fun byHostAuthority(hostAuthority: String): List<AbandonedServerIdentityEntity>

    /**
     * The reattachment trigger's own read — every abandoned row
     * sharing [lane] AND an EXACT [serverFingerprint] match. Sourced by
     * IDENTITY rather than address: a server that moved address (DHCP) keeps
     * its OLD `hostAuthority` on the dead-letter row written at unenroll
     * time, so [byHostAuthority] keyed to the enrolling call's NEW
     * `hostAuthority` excludes that row before fingerprint corroboration
     * ever runs — the exact defect this query closes. `serverFingerprint`
     * is never null here in practice (the caller guards a null
     * [com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade.attemptReattachment]'s
     * own `newFingerprint` before calling — fingerprint corroboration is the
     * only basis, never treat a missing fingerprint as a wildcard); SQLite's
     * own `= NULL` semantics (always false, never a match) would refuse a
     * null candidate row regardless, a fail-closed posture.
     *
     * Exactly one candidate reattaches (applied at the server grain); zero or
     * more-than-one both resolve to fresh identity —
     * two dead-letter rows sharing one lane's fingerprint is itself an
     * unresolvable identity ambiguity (which one is this fresh enrollment
     * reviving?), dropped with no `hostAuthority` tiebreaker.
     *
     * **Scope truth — only server-minted identity is ever offered here.**
     * This query is issued for the Jellyfin
     * and Plex lanes (`machineIdentifier`, a server-minted GUID). The
     * Subsonic lane mints no identity, persists a null `serverFingerprint`,
     * and never issues this read — an address-derived proxy is refused
     * because it would let a different server at a vacated address corroborate as
     * the same one. See
     * [com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade]'s
     * `attemptReattachment` KDoc for the full scope boundary.
     *
     * **Backed by the `(lane, serverFingerprint)` index** on
     * `abandoned_server_identity` (declared on [AbandonedServerIdentityEntity],
     * created by `MIGRATION_38_39`). The composite's leading `lane` column and
     * trailing `serverFingerprint` column exactly match this query's two-column
     * equality predicate, so SQLite serves it from the index. The index was
     * added by amending `MIGRATION_38_39` in place before any device ran it;
     * dead-letter rows are few, so the index is hygiene over need, not a hot path.
     */
    @Query("SELECT * FROM abandoned_server_identity WHERE lane = :lane AND serverFingerprint = :serverFingerprint")
    suspend fun byFingerprintAndLane(serverFingerprint: String, lane: ServerLane): List<AbandonedServerIdentityEntity>

    /** Removed on a successful reattachment (the dead-letter is discharged —
     *  the witness rows now live under the NEW `serverId`) — also used
     *  defensively to clear any dead-letter row whose `serverId` collides
     *  with a freshly-minted one (impossible by construction, idempotent to
     *  call regardless). */
    @Query("DELETE FROM abandoned_server_identity WHERE serverId = :serverId")
    suspend fun deleteByServerId(serverId: String)
}
