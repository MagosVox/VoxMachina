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

package com.voxmachinaaudio.player.data.enrichment.writeback

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import com.voxmachinaaudio.player.data.db.readPayloadInPieces

/**
 * DAO over `sidecar_art_backup`, keyed by folder location (a composite
 * lookup, not a `songId` point-lookup) — see [SidecarArtBackupEntity]'s own
 * class KDoc for the full "why."
 *
 * Minimal CRUD: an existence check, a piece read of the image and an
 * insert-or-replace. No query returns the image in a row.
 * [SidecarArtWritePort] is the sole production caller.
 *
 * **No re-anchor primitive on this table.** A table keyed by a folder's own
 * stable SAF coordinates has nothing to re-anchor on a `songId` churn.
 * [com.voxmachinaaudio.player.data.enrichment.writeback.TagWriteBackOrchestrator.rebind]'s
 * own sidecar leg has no re-anchor step for the same reason.
 */
@Dao
interface SidecarArtBackupDao {

    /** Whether a backup exists for the sidecar's stable folder location.
     *  [SidecarArtWritePort] uses it to decide whether a conflict-replace
     *  needs a fresh backup capture (true means the pristine original is
     *  ALREADY backed up — see [SidecarArtBackupEntity]'s own class KDoc on
     *  immutability). A second song sharing the SAME folder resolves to the
     *  SAME row (the same-folder double-capture bug is a free consequence of
     *  this key shape, not a separate guard). */
    @Query(
        "SELECT EXISTS(SELECT 1 FROM sidecar_art_backup WHERE treeAuthority = :treeAuthority " +
            "AND parentDocId = :parentDocId AND backupFileName = :backupFileName)",
    )
    suspend fun existsByFolderKey(treeAuthority: String, parentDocId: String, backupFileName: String): Boolean

    /** A revert's source bytes, read in pieces from one snapshot: the image can be larger than one
     *  CursorWindow. Null when no row exists for the folder location. */
    @Transaction
    suspend fun readBackupArt(treeAuthority: String, parentDocId: String, backupFileName: String): ByteArray? =
        readPayloadInPieces(
            length = { backupArtLength(treeAuthority, parentDocId, backupFileName) },
            piece = { start, count -> backupArtPiece(treeAuthority, parentDocId, backupFileName, start, count) },
        )

    /** Byte length of the stored image; null for no row. Use [readBackupArt]. */
    @Query(
        "SELECT length(backupArtBytes) FROM sidecar_art_backup WHERE treeAuthority = :treeAuthority " +
            "AND parentDocId = :parentDocId AND backupFileName = :backupFileName",
    )
    suspend fun backupArtLength(treeAuthority: String, parentDocId: String, backupFileName: String): Long?

    /** [count] bytes of the stored image from the 1-based position [start]. Use [readBackupArt]. */
    @Query(
        "SELECT substr(backupArtBytes, :start, :count) FROM sidecar_art_backup " +
            "WHERE treeAuthority = :treeAuthority AND parentDocId = :parentDocId " +
            "AND backupFileName = :backupFileName LIMIT 1",
    )
    suspend fun backupArtPiece(
        treeAuthority: String,
        parentDocId: String,
        backupFileName: String,
        start: Long,
        count: Int,
    ): ByteArray?

    /** Insert-or-replace, keyed on the composite folder-location PK.
     *  [SidecarArtWritePort] only ever calls this on a FIRST-EVER
     *  conflict-replace for a given folder+filename (see [existsByFolderKey]
     *  usage above) — a caller that upserts over an EXISTING row would
     *  defeat the immutable-backup discipline [SidecarArtBackupEntity]'s
     *  class KDoc documents; this method itself does not enforce that —
     *  the caller owns the read-before-write discipline. */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(row: SidecarArtBackupEntity)

    /** Explicit delete by folder location — **there is currently NO
     *  production caller of this method** (grep-confirmed; see
     *  `MainActivity.kt`'s own wiring comment, which names this same gap).
     *  A future "forget this folder's enrichment backup" sweep is a
     *  SEPARATE, not-yet-built feature, not wired here. A FILL never has a row to delete; a CONFLICT's
     *  backup is retained indefinitely otherwise. */
    @Query(
        "DELETE FROM sidecar_art_backup WHERE treeAuthority = :treeAuthority " +
            "AND parentDocId = :parentDocId AND backupFileName = :backupFileName",
    )
    suspend fun deleteByFolderKey(treeAuthority: String, parentDocId: String, backupFileName: String)
}
