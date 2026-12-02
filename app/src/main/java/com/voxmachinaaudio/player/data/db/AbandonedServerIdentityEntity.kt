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

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * One row per unenrolled server whose [com.voxmachinaaudio.player.data.db.NetworkTrackWitnessEntity]
 * rows were left behind — backs corroborated reattachment when the same
 * server is re-enrolled. The table is created by `MIGRATION_37_38`; v39
 * (`MIGRATION_38_39`) dropped its `hostAuthority` index and added a
 * `(lane, serverFingerprint)` index backing [AbandonedServerIdentityDao.byFingerprintAndLane]
 * (see the `@Entity` `indices` below). See [AppDatabase]'s own
 * `version = 39` / `MIGRATION_38_39` KDocs.
 *
 * **The problem this closes.** [ServerEnrollmentDao.unenroll] is a hard
 * `DELETE` — the enrollment row that would otherwise carry the abandoned
 * server's `hostAuthority`/[ServerEnrollmentEntity.serverFingerprint]
 * pairing is gone the instant that call returns, and no other
 * table survives it to let a FRESH re-enroll of the SAME server recognize
 * its own witness history. This table is a deliberate DEAD-LETTER row,
 * written at unenroll time, read ONLY at enroll time (by `lane` and
 * `serverFingerprint` — the reattachment trigger), and deleted the moment
 * reattachment succeeds OR
 * never touched again if it does not (not itself a witness
 * row, but the same "never silently lose the evidence a future
 * corroboration needs" discipline).
 *
 * **NEVER an egress/auth surface.** This table is consulted
 * ONLY by [ServerEnrollmentFacade][com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade]'s
 * enroll/unenroll bodies — [com.voxmachinaaudio.player.network.util.EgressPolicy]'s
 * enrolled-admission oracle reads `enrolled_server` alone and MUST NEVER be
 * widened to consult this table (an abandoned row is, by definition, NOT
 * currently enrolled — granting it egress admission would be a
 * security regression, which is why a live-looking enrollment row is not kept around).
 * [serverFingerprint] is identity corroboration metadata ONLY, never a
 * credential/token (mirrors [ServerEnrollmentEntity.serverFingerprint]'s own
 * credential-free pin) — nullable, since a legacy enrollment may be
 * unenrolled with no fingerprint ever having been captured (the
 * "corroboration fails ⇒ fresh identity" fallback covers this honestly,
 * never a wildcard match).
 *
 * **Minimal DAO surface by design** (no speculative
 * abstractions): write-at-unenroll, read-by-(`lane`, `serverFingerprint`),
 * delete-on-reattach. See [AbandonedServerIdentityDao].
 */
@Entity(
    tableName = "abandoned_server_identity",
    // Indexed on (`lane`, `serverFingerprint`) — backs the reattachment trigger's
    // read [AbandonedServerIdentityDao.byFingerprintAndLane] (composite order
    // matches its two-column equality predicate; `lane` first). The test-only
    // [AbandonedServerIdentityDao.byHostAuthority]
    // diagnostic still runs as an unindexed scan (it queries `hostAuthority` alone,
    // which this composite does not cover — an unindexed scan suffices for so few rows).
    indices = [Index(value = ["lane", "serverFingerprint"])],
)
data class AbandonedServerIdentityEntity(
    /** The OLD `serverId` this row's witness rows are still keyed under —
     *  the reattachment target if this row's evidence corroborates a fresh
     *  enroll. Primary key: at most one dead-letter row per abandoned server
     *  (a second unenroll of the same, never-reattached `serverId` cannot
     *  happen — `serverId` is minted fresh per enroll, never reused). */
    @PrimaryKey val serverId: String,
    /** [ServerEnrollmentEntity.hostAuthority] at the moment of unenroll.
     *  Diagnostic-only surface — the reattachment trigger reads by (`lane`, `serverFingerprint`)
     *  via [AbandonedServerIdentityDao.byFingerprintAndLane] instead. The column
     *  is retained (unenroll-time provenance) but unindexed; the address-keyed
     *  [AbandonedServerIdentityDao.byHostAuthority] read remains as a test-only
     *  diagnostic (an unindexed scan over the few rows). */
    val hostAuthority: String,
    /** [ServerEnrollmentEntity.serverFingerprint] at the moment of unenroll —
     *  null for a legacy enrollment that never had a fingerprint captured
     *  (fail-safe: corroboration against a null fingerprint always fails,
     *  never treated as a wildcard match — fresh identity results). */
    val serverFingerprint: String?,
    val lane: ServerLane,
    /** Wall-clock instant of the unenroll (epoch ms) — diagnostic only; no
     *  age-based eviction reads this column (this table has no grace-window
     *  concept of its own; a dead-letter row is removed ONLY on a successful
     *  reattachment, never by age). */
    val unenrolledAtMs: Long,
)
