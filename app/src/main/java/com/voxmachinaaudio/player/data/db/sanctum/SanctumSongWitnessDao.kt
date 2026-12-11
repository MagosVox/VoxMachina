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
import com.voxmachinaaudio.player.data.db.NARROW_PAGE_SIZE
import com.voxmachinaaudio.player.data.db.SANCTUM_PAGE_SIZE
import com.voxmachinaaudio.player.data.db.TEXT_KEYSET_START
import com.voxmachinaaudio.player.data.db.drainKeysetBy

/**
 * DAO over `sanctum_song_witness` — the per-fingerprint song-witness snapshot table.
 *
 * **Upsert semantics:** [upsertByFingerprint] uses `INSERT OR REPLACE` keyed on
 * `fingerprint` (the table's PRIMARY KEY). On every qualified `whole_track` event,
 * the snapshotter in `SanctumWriter` calls this method. Title/artist reflect
 * the most recent observation; the row is a denormalized snapshot, not a ledger.
 *
 * **Fingerprint format:** `title | artist | durationBucket30ms` per
 * `Fingerprinter.kt:55`. Joins `logical_song.fingerprint`.
 *
 * **[deleteAll] and [insertAll]** are reserved for
 * [com.voxmachinaaudio.player.data.sanctum.SanctumArchiveIo] `commitRestore`
 * (wholesale table replace). No other caller should invoke [deleteAll] outside a
 * restore transaction.
 *
 * **[selectAllFingerprints]** is consumed by `SanctumReconciler` to compute
 * the set of fingerprints we have ever witnessed, as the starting point for
 * missing-fingerprint detection.
 */
@Dao
interface SanctumSongWitnessDao {

    /**
     * Upsert a witness row by fingerprint (INSERT OR REPLACE).
     *
     * On conflict (same `fingerprint` PRIMARY KEY), the existing row is replaced —
     * title/artist/lastWitnessTs/lastWitnessedSongId are all refreshed to the
     * most recent observation. This is the intended semantics: the witness always
     * reflects the most recent qualified play, not the first.
     */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertByFingerprint(row: SanctumSongWitnessEntity)

    /** Returns the witness row for [fp], or null if never witnessed. */
    @Query("SELECT * FROM sanctum_song_witness WHERE fingerprint = :fp")
    suspend fun getByFingerprint(fp: String): SanctumSongWitnessEntity?

    /**
         * Returns the most-recently-witnessed row whose `lastWitnessedSongId` equals
         * [songId], or null. Durable name resolution for the Memoriae Sacrae
         * firsts: the chamber knows a first only by its `songId` (from the event
         * log), but the witness is fingerprint-keyed; this reverse lookup recovers the
         * durable title/artist by the song id last observed for that fingerprint. It
         * survives library deletion (the witness row persists). `ORDER BY lastWitnessTs
         * DESC LIMIT 1` disambiguates the rare case where two fingerprints last resolved
         * to the same MediaStore id.
         */
    @Query(
        "SELECT * FROM sanctum_song_witness WHERE lastWitnessedSongId = :songId " +
            "ORDER BY lastWitnessTs DESC LIMIT 1"
    )
    suspend fun getByLastWitnessedSongId(songId: Long): SanctumSongWitnessEntity?

    /**
         * Returns all fingerprints in the witness table.
         *
         * Consumed by `SanctumReconciler` to compute the full witnessed set
         * for missing-fingerprint detection. Read as [fingerprintsPage] pages in fingerprint
         * order ([drainKeysetBy]); a fingerprint is `title|artist|duration bucket`, never empty, so
         * the empty-string seed sorts below every one.
         */
    suspend fun selectAllFingerprints(): List<String> =
        drainKeysetBy(NARROW_PAGE_SIZE, TEXT_KEYSET_START, { it }, ::fingerprintsPage)

    /** One bounded page of [selectAllFingerprints]: the fingerprints after [afterFingerprint], in fingerprint order. */
    @Query(
        "SELECT fingerprint FROM sanctum_song_witness WHERE fingerprint > :afterFingerprint " +
            "ORDER BY fingerprint LIMIT :limit"
    )
    suspend fun fingerprintsPage(afterFingerprint: String, limit: Int): List<String>

    /**
         * Deletes all rows from `sanctum_song_witness`.
         * Reserved for `SanctumArchiveIo.commitRestore`. Do not call outside a
         * restore transaction.
         */
    @Query("DELETE FROM sanctum_song_witness")
    suspend fun deleteAll()

    /**
         * Batch insert for restore. Called by `SanctumArchiveIo.commitRestore`
         * immediately after [deleteAll] inside a `db.withTransaction` block.
         */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(rows: List<SanctumSongWitnessEntity>)

    /**
         * Returns all rows from `sanctum_song_witness`.
         *
         * Called by `SanctumArchiveIo.collectAndSeal` to export the full
         * table into the archive envelope. Read as [rowsPage] pages in fingerprint order
         * ([drainKeysetBy]).
         */
    suspend fun selectAll(): List<SanctumSongWitnessEntity> =
        drainKeysetBy(SANCTUM_PAGE_SIZE, TEXT_KEYSET_START, { it.fingerprint }, ::rowsPage)

    /** One bounded page of [selectAll]: the rows after [afterFingerprint], in fingerprint order (5 columns and two tag texts, about 0.3 KB a row). */
    @Query("SELECT * FROM sanctum_song_witness WHERE fingerprint > :afterFingerprint ORDER BY fingerprint LIMIT :limit")
    suspend fun rowsPage(afterFingerprint: String, limit: Int): List<SanctumSongWitnessEntity>
}
