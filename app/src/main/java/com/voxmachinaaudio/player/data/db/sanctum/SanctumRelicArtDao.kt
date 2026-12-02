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

package com.voxmachinaaudio.player.data.db.sanctum

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query

/**
 * DAO over `sanctum_relic_art` — the Tier-1 cornerstone relic-art BLOB table.
 *
 * **Writer discipline — TWO write paths:**
 *  - [insert] (IGNORE, first-wins) — the burst-qualify-race defense (see below).
 *  - [upsert] (REPLACE) — the cornerstone reconciler in `SanctumWriter`. It
 *    DELIBERATELY overwrites the `first_song_whole` row to retarget the relic to the
 *    listener's TRUE first whole-track (earliest `sanctum_events` row), which the
 *    relic infrastructure — deployed one schema version after the event log — may not
 *    have captured. The reconciler short-circuits only once `relic.songId` already
 *    equals the true first; it is NOT a blanket no-op-if-present.
 * [deleteAll] and [insertAll] are reserved exclusively for
 * [com.voxmachinaaudio.player.data.sanctum.SanctumArchiveIo] `commitRestore`
 * (wholesale table replace). No other caller should invoke [deleteAll] outside a
 * restore transaction.
 *
 * **IGNORE conflict strategy on [insert]:** "first wins" — protects the non-atomic
 * check-then-insert against the burst-qualify race (two qualifying plays close in
 * time both observing a null row). With REPLACE the second would clobber the first.
 * The reconciler intentionally uses the separate [upsert] (REPLACE) path when it
 * must correct a stale capture; the two paths are distinct by design.
 */
@Dao
interface SanctumRelicArtDao {

    /** Returns the relic-art row for [key], or null if no row exists for that slot. */
    @Query("SELECT * FROM sanctum_relic_art WHERE relicKey = :key")
    suspend fun getByRelicKey(key: String): SanctumRelicArtEntity?

    /**
     * Inserts a relic-art row. IGNORE conflict strategy honours the "first song
     * summoned whole" cornerstone doctrine: on PRIMARY KEY collision, the
     * existing row is preserved and the new insert is silently dropped. This
     * is the load-bearing defense against the burst-qualify race where two
     * snapshotter calls both observe `getByRelicKey == null` and both reach
     * this insert; the first row wins. Callers should still check
     * [getByRelicKey] first to short-circuit the decode/encode cost.
     */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(row: SanctumRelicArtEntity)

    /**
     * Upserts (INSERT OR REPLACE) a relic-art row by `relicKey`.
     *
     * **Cornerstone true-first reconciliation.** Unlike [insert]
     * (first-wins IGNORE, a defense against the burst-qualify race), this path
     * DELIBERATELY overwrites the `first_song_whole` row so the cornerstone relic ART
     * can be reconciled to the listener's TRUE first whole-track (the earliest
     * `sanctum_events` row), capturing that song's album art while it still resolves in
     * the library. This is not a race — the reconciler targets the deterministic
     * `MIN(startTs)` song, so the replace converges on one stable answer. The relic
     * infrastructure post-dates the event log by one schema version, so the original
     * first-wins-from-activation capture could be a LATER song than the true first;
     * this corrects that. (The durable NAME lives in `sanctum_song_witness`, not here —
     * no relic schema change.) Sole production caller: `SanctumWriter` cornerstone
     * reconciler; `SanctumArchiveIo.commitRestore` uses [insertAll], not this.
     */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(row: SanctumRelicArtEntity)

    /**
     * Deletes all rows from `sanctum_relic_art`.
     * Reserved for `SanctumArchiveIo.commitRestore`. Do not call outside a
     * restore transaction.
     */
    @Query("DELETE FROM sanctum_relic_art")
    suspend fun deleteAll()

    /**
     * Batch insert for restore. Called by `SanctumArchiveIo.commitRestore`
     * immediately after [deleteAll] inside a `db.withTransaction` block.
     */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(rows: List<SanctumRelicArtEntity>)

    /**
     * Returns all rows from `sanctum_relic_art`.
     *
     * Called by `SanctumArchiveIo.collectAndSeal` to export the full
     * table into the archive envelope.
     */
    @Query("SELECT * FROM sanctum_relic_art")
    suspend fun selectAll(): List<SanctumRelicArtEntity>
}
