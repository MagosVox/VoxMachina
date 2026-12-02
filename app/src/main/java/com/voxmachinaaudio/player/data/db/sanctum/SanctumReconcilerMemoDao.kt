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
import androidx.room.Update

/**
 * DAO over `sanctum_reconciler_memo` — the loss-detection intermediate-state table.
 *
 * **Controlled-mutation semantics:** this table is not insert-only.
 * `SanctumReconciler` performs:
 *  - [insert] on first disappearance of a fingerprint.
 *  - [update] on each subsequent scan while the fingerprint remains absent.
 *  - [deleteByFingerprint] when the fingerprint reappears.
 *
 * **No [deleteAll] / [insertAll]:** the memo table is intermediate state, NOT
 * archived. It is intentionally absent from the `SanctumArchive` envelope.
 * On restore, `SanctumReconciler` rebuilds memo state from scratch. Including
 * bulk-replace primitives here would invite incorrect restore-path usage.
 *
 * **Fingerprint format:** `title | artist | durationBucket30ms` per
 * `Fingerprinter.kt:55`. Joins `logical_song.fingerprint`.
 */
@Dao
interface SanctumReconcilerMemoDao {

    /** Returns the memo row for [fp], or null if no loss-watch is in progress. */
    @Query("SELECT * FROM sanctum_reconciler_memo WHERE fingerprint = :fp")
    suspend fun getByFingerprint(fp: String): SanctumReconcilerMemoEntity?

    /**
     * Inserts a new memo row for a fingerprint on its first observed disappearance.
     * ABORT conflict strategy — the reconciler should have checked [getByFingerprint]
     * first; a duplicate insert indicates a logic error.
     */
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(row: SanctumReconcilerMemoEntity)

    /**
     * Updates an existing memo row — increments `consecutiveMissingScans` and
     * refreshes `lastScanTs`. Called on each subsequent scan-completion event while
     * the fingerprint remains absent.
     */
    @Update
    suspend fun update(row: SanctumReconcilerMemoEntity)

    /**
     * Deletes the memo row for [fp] — called when the fingerprint reappears in
     * the `songs` table, canceling the loss-watch for that fingerprint.
     */
    @Query("DELETE FROM sanctum_reconciler_memo WHERE fingerprint = :fp")
    suspend fun deleteByFingerprint(fp: String)

    /**
     * Every fingerprint with an in-flight loss-watch memo row.
     *
     * Read-only (NOT a bulk-replace primitive — the "no `deleteAll`/`insertAll`"
     * rule above stands). Consumed by [com.voxmachinaaudio.player.data.sanctum.SanctumReconciler]
     * for the orphaned-memo sweep: a witness row can be wholesale-replaced by a
     * `.vox-annal` restore (`SanctumArchiveIo.commitRestore`), dropping a
     * fingerprint out of the witnessed set while its memo survives. Such a memo
     * can never graduate (no witness row to name the loss), so the reconciler
     * deletes it rather than leaking a permanent inert counter row.
     */
    @Query("SELECT fingerprint FROM sanctum_reconciler_memo")
    suspend fun selectAllFingerprints(): List<String>
}
