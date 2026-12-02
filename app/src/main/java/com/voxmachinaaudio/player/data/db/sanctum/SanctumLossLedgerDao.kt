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
import kotlinx.coroutines.flow.Flow

/**
 * DAO over `sanctum_loss_ledger` — the append-only, monotonic ledger of confirmed
 * losses. See [SanctumLossLedgerEntity] for the doctrine.
 *
 * **Surface grows only as consumers need it.** [insert] (append) and
 * [selectAllFingerprints] (already-graduated set) serve graduation; [selectAll]
 * (full export read) and [insertAll] (the union-merge restore primitive) serve
 * backup carriage.
 *
 * **No delete, no update, no wholesale-replace primitive.** The ledger is
 * insert-only for life. Restore union-merges via [insertAll]'s
 * IGNORE-on-conflict — it never `deleteAll()`s — so no `deleteAll`/bulk-replace
 * primitive is offered here, by design, to keep an incorrect wholesale-replace
 * restore path unreachable.
 */
@Dao
interface SanctumLossLedgerDao {

    /**
     * Append a graduated loss.
     *
     * `OnConflictStrategy.IGNORE` on the [SanctumLossLedgerEntity.fingerprint]
     * PRIMARY KEY: the ledger is monotonic, so a fingerprint already recorded
     * keeps its ORIGINAL (earliest) row and a re-graduation attempt is a no-op.
     * In normal operation no conflict arises — [SanctumReconciler][com.voxmachinaaudio.player.data.sanctum.SanctumReconciler]
     * excludes already-graduated fingerprints from the missing-watch set, so a
     * graduated fingerprint never re-accrues a memo to graduate again — IGNORE is
     * the belt-and-suspenders guarantee that the earliest loss row is never
     * overwritten. Called only inside the graduation transaction.
     */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(row: SanctumLossLedgerEntity)

    /**
     * Every fingerprint already recorded in the ledger.
     *
     * Consumed by [SanctumReconciler][com.voxmachinaaudio.player.data.sanctum.SanctumReconciler]
     * to subtract already-graduated losses from the missing-watch set: the ledger
     * is monotonic, so one continuous absence yields exactly one row and a
     * graduated fingerprint is never re-watched (no repeated 30-day
     * re-graduation churn).
     */
    @Query("SELECT fingerprint FROM sanctum_loss_ledger")
    suspend fun selectAllFingerprints(): List<String>

    /**
     * Every ledger row, oldest loss first (`detectedTs ASC`) — the one-shot suspend read
     * for the archive export side
     * ([com.voxmachinaaudio.player.share.SanctumArchiveIo.collectAndSeal]).
     *
     * The Codex XXXVII render does NOT read this; it uses the reactive
     * [observeAll], which shares this exact query and sort so a loss graduating while the
     * Codex is open appears without a screen re-entry. The sort is doctrine: oldest at
     * top, newest at bottom.
     */
    @Query("SELECT * FROM sanctum_loss_ledger ORDER BY detectedTs ASC")
    suspend fun selectAll(): List<SanctumLossLedgerEntity>

    /**
     * Reactive stream of every ledger row, oldest loss first (`detectedTs ASC`) — the
     * Codex XXXVII render read. Same query and sort as [selectAll] (the sort is
     * doctrine: oldest at top, newest at bottom), offered as a `Flow` so the entry
     * body observes a loss that graduates while the Codex is already open, without a
     * screen re-entry. [selectAll] remains the one-shot suspend read for the archive
     * export side; this is purely an additional reactive consumer of the same
     * table, not a replacement.
     */
    @Query("SELECT * FROM sanctum_loss_ledger ORDER BY detectedTs ASC")
    fun observeAll(): Flow<List<SanctumLossLedgerEntity>>

    /**
     * Union-merge a batch of ledger rows into the on-device table (restore).
     *
     * `OnConflictStrategy.IGNORE` on the fingerprint PRIMARY KEY makes this the
     * insert-only union-merge primitive the restore path needs: an archived loss
     * absent on-device is inserted; a fingerprint already present on-device is a
     * no-op (the device keeps its OWN witnessed row — it does not overwrite its
     * witnessed `detectedTs` with a foreign archive's); and an on-device loss
     * absent from the archive is untouched (there is no delete). A restore can
     * therefore only ADD to the ledger, never surrender a recorded loss to an
     * older archive (sanctum.SF1).
     */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertAll(rows: List<SanctumLossLedgerEntity>)

    /**
     * Reactive reveal sentinel: `true` once ANY loss has graduated.
     *
     * A whole-table EXISTS — the earned `sanctum_loss_ledger` doubles as its own
     * sentinel (no `sanctum_events` co-write). Simpler than the
     * axis/value-scoped `reliquariumUnlockedFlow` mould it mirrors, because this
     * table exists solely to hold losses, so its non-emptiness IS the signal.
     *
     * **Carry compliance (sanctum.SF1):** because `sanctum_loss_ledger` is carried in the
     * `.vox-annal` envelope and union-merged on restore, THIS sentinel
     * survives — it re-emits `true` on a fresh device without re-graduating a loss,
     * deriving from the carried table's presence, not a DataStore latch.
     *
     * The full reveal is `sanctumUnlocked && firstLossGraduated`. The OTHER half,
     * `sanctumUnlocked`, is a `SanctumPreferenceStore` latch the archive does NOT
     * carry — so on a fresh device XXXVII, like the whole Codex Machina tier, stays
     * veiled until the Sanctum rite is re-performed, then reveals at once because
     * this loss half already survived. This sentinel guarantees only that the
     * loss-earned condition is not re-earned; it does not carry the tier's own gate.
     */
    @Query("SELECT EXISTS(SELECT 1 FROM sanctum_loss_ledger)")
    fun firstLossGraduatedFlow(): Flow<Boolean>
}
